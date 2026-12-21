package com.stockflow.notification.internal.controller;

import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.internal.controller.dto.UserNotificationResponse;
import com.stockflow.notification.internal.service.UserInbox;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The inbox row as the client gets it: the dedupe key is what tells the quote notices apart (HOP-DONG-API-A §2). */
class UserInboxWebMapperTest {

    private final UserInboxWebMapper mapper = new UserInboxWebMapperImpl();

    @Test
    void exposesTheDedupeKeyOfEachQuoteNotice() {
        UUID quote = UUID.randomUUID();
        for (String key : new String[] {"quote:%s:expiring:r2", "quote:%s:expired:r2", "quote-unanswered:%s:r2",
                "quote-unanswered-again:%s:r2"}) {
            UserNotificationResponse response = mapper.toResponse(item(quote, key.formatted(quote), null));

            assertThat(response.dedupeKey()).isEqualTo(key.formatted(quote));
            assertThat(response.sourceId()).isEqualTo(quote.toString());
            assertThat(response.read()).isFalse();
        }
    }

    @Test
    void readIsWhetherItWasRead() {
        Instant at = Instant.parse("2026-12-22T03:00:00Z");

        assertThat(mapper.toResponse(item(UUID.randomUUID(), "k", at)).read()).isTrue();
    }

    private static UserInbox.Item item(UUID quote, String dedupeKey, Instant readAt) {
        return new UserInbox.Item(UUID.randomUUID(), "SALES_FOLLOW_UP", InboxSeverity.WARN, "t", "b",
                "/admin/quotes/" + quote, "QUOTE", quote.toString(), dedupeKey,
                Instant.parse("2026-12-22T02:00:00Z"), readAt);
    }
}
