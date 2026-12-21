package com.stockflow.notification.internal.service;

import com.stockflow.contracts.QuoteExpiringSoon;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Quote follow-up A1 and A2: what each side is told, where it links, and the key that makes it once per revision. */
class QuoteValidityNotificationListenerTest {

    private final UUID quote = UUID.randomUUID();
    private final UUID customer = UUID.randomUUID();
    /** 17:00 on 24/12/2026 in Vietnam. */
    private final Instant validUntil = Instant.parse("2026-12-24T10:00:00Z");

    @Test
    @DisplayName("expiring: the customer's bell links the storefront quote, Sales' inbox the back-office one, both keyed "
            + "by revision and naming the validity in Vietnam time")
    void expiring() {
        QuoteExpiringSoon event = new QuoteExpiringSoon(quote, "BG-261214-0001", customer, 2, validUntil,
                Instant.parse("2026-12-21T03:00:00Z"));

        InboxMessage customerNotice = QuoteValidityNotificationListener.customerExpiring(event);
        assertThat(customerNotice.dedupeKey()).isEqualTo("customer-quote:" + quote + ":expiring:r2");
        assertThat(customerNotice.link()).isEqualTo("/account/quotes/" + quote);
        assertThat(customerNotice.title()).contains("BG-261214-0001");
        assertThat(customerNotice.body()).contains("17:00 24/12/2026");
        assertThat(customerNotice.severity()).isEqualTo(InboxSeverity.WARN);

        InboxMessage salesNotice = QuoteValidityNotificationListener.salesExpiring(event);
        assertThat(salesNotice.dedupeKey()).isEqualTo("quote:" + quote + ":expiring:r2");
        assertThat(salesNotice.link()).isEqualTo("/admin/quotes/" + quote);
        assertThat(salesNotice.body()).contains("17:00 24/12/2026");
    }

    @Test
    @DisplayName("expired: only the sweep's move to EXPIRED tells anybody; keyed by revision")
    void expired() {
        QuoteStatusChanged expired = new QuoteStatusChanged(quote, "BG-261214-0001", customer, 3, "SENT", "EXPIRED",
                null, validUntil);
        assertThat(QuoteValidityNotificationListener.expired(expired)).isTrue();
        assertThat(QuoteValidityNotificationListener.expired(new QuoteStatusChanged(quote, "BG-261214-0001", customer,
                3, "DRAFT", "SENT", UUID.randomUUID(), validUntil))).isFalse();

        assertThat(QuoteValidityNotificationListener.customerExpired(expired).dedupeKey())
                .isEqualTo("customer-quote:" + quote + ":expired:r3");
        assertThat(QuoteValidityNotificationListener.salesExpired(expired).dedupeKey())
                .isEqualTo("quote:" + quote + ":expired:r3");
        assertThat(QuoteValidityNotificationListener.salesExpired(expired).link()).isEqualTo("/admin/quotes/" + quote);
    }
}
