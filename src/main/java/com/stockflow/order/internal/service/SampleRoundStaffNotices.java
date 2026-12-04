package com.stockflow.order.internal.service;

import com.stockflow.identity.api.IdentityService;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.order.internal.domain.ProductionOrder;
import com.stockflow.order.internal.domain.SampleRound;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Audit P3: the Production Coordinator hears in the bell when the customer answers SKUs of a print sample round - they
 * open the next round, or nothing is left to do but wait for mass printing - instead of finding out on the queue.
 * Whoever may work the rounds is told: the holders of {@code production-orders:UPDATE}, the permission the coordinator's
 * sample endpoints ask. Posted in the answer's own transaction, so the notice exists exactly when the answer does; once
 * per round and answer ({@code sample-round-answered:<round>:<moment>}). The notice names the production order's code
 * and the round only - never the customer's note.
 */
@Component
class SampleRoundStaffNotices {

    private static final Logger log = LoggerFactory.getLogger(SampleRoundStaffNotices.class);

    /** The permission of the coordinator's sample-round writes ({@code ProductionSampleRoundController}). */
    static final String WORKS_SAMPLE_ROUNDS = "production-orders:UPDATE";
    static final String CATEGORY = "PRINT_SAMPLE";

    private final IdentityService identities;
    private final Inbox inbox;

    SampleRoundStaffNotices(IdentityService identities, Inbox inbox) {
        this.identities = identities;
        this.inbox = inbox;
    }

    /** @return how many coordinators were newly told */
    int answered(ProductionOrder production, SampleRound round, java.time.Instant at) {
        List<UUID> coordinators = identities.notificationRecipientsHolding(WORKS_SAMPLE_ROUNDS, null).stream()
                .map(StaffContact::userId).distinct().toList();
        if (coordinators.isEmpty()) {
            log.warn("Production order {}: the customer answered print sample round {} and nobody holds {}",
                    production.code(), round.roundNo(), WORKS_SAMPLE_ROUNDS);
            return 0;
        }
        ResourceBundle texts = ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
        String outcome = round.result() == null ? "partial" : round.result() == SampleRound.Result.APPROVED
                ? "approved" : "reprint";
        return inbox.post(coordinators, new InboxMessage(CATEGORY, round.result() == SampleRound.Result.REPRINT_REQUESTED
                ? InboxSeverity.WARN : InboxSeverity.INFO,
                texts.getString("inbox.sample.answered." + outcome + ".title").formatted(round.roundNo(),
                        production.code()),
                texts.getString("inbox.sample.answered." + outcome + ".body").formatted(round.roundNo(),
                        production.code()),
                "/production/orders/" + production.id(), "PRODUCTION_ORDER", production.id().toString(),
                "sample-round-answered:%s:%d".formatted(round.id(), at.toEpochMilli())));
    }
}
