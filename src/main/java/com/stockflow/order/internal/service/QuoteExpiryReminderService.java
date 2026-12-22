package com.stockflow.order.internal.service;

import com.stockflow.contracts.QuoteExpiringSoon;
import com.stockflow.order.internal.domain.QuoteExpiryReminders;
import com.stockflow.order.internal.domain.QuoteFollowUpTimes;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Quote follow-up A1: a sent quote close to the end of its validity ({@link QuoteFollowUpTimes#expiryReminderDue}) is
 * marked reminded and {@link QuoteExpiringSoon} published, in one transaction - the notification module tells the
 * customer (bell and e-mail) and whoever looks after the customer after the commit. The mark is what makes it once per
 * revision: a run that dies before the commit leaves nothing marked and nothing published, and the next run finds the
 * same quotes; a run after it finds them marked. Nothing about the quote itself changes.
 */
@Service
public class QuoteExpiryReminderService {

    private final QuoteExpiryReminders reminders;
    private final QuoteFollowUpTimes times;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    QuoteExpiryReminderService(QuoteExpiryReminders reminders, QuoteFollowUpTimes times,
                               ApplicationEventPublisher events, Clock clock) {
        this.reminders = reminders;
        this.times = times;
        this.events = events;
        this.clock = clock;
    }

    /**
     * Reminds the quotes due now, at most {@code limit}, the soonest to expire first.
     *
     * @return how many were reminded
     */
    @Transactional
    public int remindDue(int limit) {
        Instant now = clock.instant();
        List<QuoteExpiryReminders.Reminded> due = reminders.markDue(now, times.expiryWindowEnd(now),
                times.reminderSentBy(now), limit);
        for (QuoteExpiryReminders.Reminded quote : due) {
            events.publishEvent(new QuoteExpiringSoon(quote.quoteId(), quote.quoteNumber(), quote.customerId(),
                    quote.revision(), quote.validUntil(), now));
        }
        return due.size();
    }
}
