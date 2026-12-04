package com.stockflow.notification.internal.service;

import com.stockflow.contracts.SampleRoundChanged;
import com.stockflow.contracts.SampleRoundReminderDue;
import com.stockflow.notification.internal.service.EmailContent.Fact;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * Decides which customer e-mail a print sample round calls for, and words it (owner decision 2026-12-03, D134): a round
 * opened for the customer to look at, more photos or videos added to the round waiting, and the reminder of a round
 * waiting too long. An answer the customer gave themselves calls for none.
 *
 * <p>Facts the event carries - the production order's code, the round's number, the days waiting - and the link to the
 * storefront's print-sample page ({@code stockflow.notification.storefront-url} + {@link #PAGE}); without that origin
 * configured the message says where to look on the customer portal instead. Never the photos: the page shows them
 * under the customer's own sign-in.</p>
 *
 * <p>Each message is named for good ({@link CustomerMessage#reference()}): the round for its opening, the round and
 * the moment for photos added, the round and the day for a reminder - so a redelivered event sends nothing twice, and
 * a second batch of photos, or the next day's reminder, is news again.</p>
 */
@Component
class SampleRoundEmailComposer {

    static final String OPENED = "sample.opened";
    static final String MEDIA_ADDED = "sample.media-added";
    static final String REMINDER = "sample.reminder";

    /** The storefront's print-sample page (the permission route {@code /my-designs/print-samples}). */
    static final String PAGE = "/my-designs/print-samples";

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy")
            .withZone(CustomerEmailComposer.BUSINESS_ZONE);

    private final CustomerEmailComposer wording;
    private final String storefront;

    SampleRoundEmailComposer(CustomerEmailComposer wording,
                             @Value("${stockflow.notification.storefront-url:}") String storefront) {
        this.wording = wording;
        String origin = storefront == null ? "" : storefront.strip();
        this.storefront = origin.endsWith("/") ? origin.substring(0, origin.length() - 1) : origin;
    }

    /** The storefront page of {@code roundId}, relative - the bell's link - or absolute when the origin is known. */
    static String page(UUID roundId) {
        return PAGE + "?round=" + roundId;
    }

    /** A round opened, or photos added to the one waiting; nothing for an answer or an older event without a change. */
    Optional<CustomerMessage> changed(SampleRoundChanged event) {
        if (SampleRoundChanged.OPENED.equals(event.change())) {
            return Optional.of(message(OPENED, event.roundId().toString(), event.customerId(), event.productionOrderCode(),
                    event.roundId(), event.roundNo(), facts -> {
                        if (event.occurredAt() != null) {
                            facts.add(new Fact(wording.bundle().getString("email.sample.fact.opened"),
                                    WHEN.format(event.occurredAt())));
                        }
                    }));
        }
        if (SampleRoundChanged.MEDIA_ADDED.equals(event.change())) {
            String source = event.roundId() + "@" + (event.occurredAt() == null ? 0 : event.occurredAt().toEpochMilli());
            return Optional.of(message(MEDIA_ADDED, source, event.customerId(), event.productionOrderCode(),
                    event.roundId(), event.roundNo(), facts -> { }));
        }
        return Optional.empty();
    }

    /** The reminder of a round still waiting: once per round and day. */
    Optional<CustomerMessage> reminder(SampleRoundReminderDue event) {
        String source = event.roundId() + "@" + event.remindedOn();
        return Optional.of(message(REMINDER, source, event.customerId(), event.productionOrderCode(), event.roundId(),
                event.roundNo(), facts -> facts.add(new Fact(wording.bundle().getString("email.sample.fact.waiting"),
                        Integer.toString(event.daysWaiting())))));
    }

    private interface Extra {
        void add(List<Fact> facts);
    }

    private CustomerMessage message(String code, String source, UUID customerId, String productionOrderCode,
                                    UUID roundId, int roundNo, Extra extra) {
        return new CustomerMessage(code, source, customerId, null, addressee -> {
            ResourceBundle m = wording.bundle();
            List<Fact> facts = new ArrayList<>();
            facts.add(new Fact(m.getString("email.sample.fact.production-order"), productionOrderCode));
            facts.add(new Fact(m.getString("email.sample.fact.round"), Integer.toString(roundNo)));
            extra.add(facts);
            List<String> outro = new ArrayList<>();
            if (storefront.isEmpty()) {
                outro.add(m.getString("email.sample.where"));
            } else {
                facts.add(new Fact(m.getString("email.sample.fact.link"), storefront + page(roundId)));
            }
            return wording.content(m, code, addressee, productionOrderCode, facts, null, outro);
        });
    }
}
