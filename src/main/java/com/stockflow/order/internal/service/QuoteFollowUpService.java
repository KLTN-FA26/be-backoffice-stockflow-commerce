package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.identity.api.SalesStaff;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.order.internal.domain.QuoteFollowUpTimes;
import com.stockflow.order.internal.domain.SalesFollowUps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.UUID;

/**
 * Quote follow-up A3: a sent quote the customer has neither accepted nor asked to change is the salesperson's to chase.
 * Once it has waited {@link QuoteFollowUpTimes#unansweredAfter} (three days unless configured) whoever looks after the
 * customer gets an inbox notice; at twice that, a second one, addressed to the active Sales Managers as well - a quote
 * left that long is a deal slipping, which a manager should see. Nothing is expired, cancelled or sent to the customer
 * here: the customer is reminded before the validity ends (A1), and chasing them stays Sales' call.
 *
 * <p>The same shape as {@link SalesFollowUpService}, and run by the same hourly job: from what the quotes look like now,
 * never an event, so a quote already waiting when this was deployed is found too. One notice per sending and stage
 * ({@code quote-unanswered:<id>:r<n>}, {@code quote-unanswered-again:<id>:r<n>}): the inbox posts a key to a recipient
 * once, so the hourly run tells nobody twice, and a run that died half way is simply run again. A quote sent again is a
 * new revision and is followed up afresh. "Whoever looks after the customer" is the owner of today, the cover, or with
 * no active owner the Sales Managers marked "cần phân công" ({@link SalesRecipients}). System text only.</p>
 */
@Service
@Transactional
public class QuoteFollowUpService {

    private static final Logger log = LoggerFactory.getLogger(QuoteFollowUpService.class);

    /** More than a sales team leaves waiting at once; the newest first, so those just past the line always fit. */
    static final int BATCH_SIZE = 200;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("HH:mm dd/MM/yyyy")
            .withZone(BusinessCalendar.ZONE);

    private final SalesFollowUps followUps;
    private final QuoteFollowUpTimes times;
    private final Inbox inbox;
    private final SalesRecipients recipients;
    private final SalesStaff salesStaff;
    private final Clock clock;

    QuoteFollowUpService(SalesFollowUps followUps, QuoteFollowUpTimes times, Inbox inbox, SalesRecipients recipients,
                         SalesStaff salesStaff, Clock clock) {
        this.followUps = followUps;
        this.times = times;
        this.inbox = inbox;
        this.recipients = recipients;
        this.salesStaff = salesStaff;
        this.clock = clock;
    }

    /**
     * What one run found, and how many recipients were told for the first time.
     *
     * @param unanswered     sent quotes unanswered past the line
     * @param stillUnanswered of those, the ones unanswered past twice the line
     */
    public record Reminded(int unanswered, int stillUnanswered, int newlyTold) {
    }

    /** Posts the notices due now; those already posted are not posted again. */
    public Reminded remindUnanswered() {
        Instant now = clock.instant();
        List<SalesFollowUps.UnansweredQuote> first = followUps.unansweredQuotes(times.firstFollowUpSentBy(now), now,
                BATCH_SIZE);
        List<SalesFollowUps.UnansweredQuote> second = followUps.unansweredQuotes(times.secondFollowUpSentBy(now), now,
                BATCH_SIZE);
        if (first.isEmpty() && second.isEmpty()) {
            return new Reminded(0, 0, 0);
        }
        ResourceBundle texts = texts();
        SalesRecipients.Chooser sales = recipients.chooser().load(java.util.stream.Stream.concat(first.stream(),
                second.stream()).map(SalesFollowUps.UnansweredQuote::customerId).toList());
        long days = times.unansweredAfter().toDays();
        int told = 0;
        for (SalesFollowUps.UnansweredQuote quote : first) {
            told += post(sales.of(quote.customerId()).userIds(), sales.of(quote.customerId()).needsAssignment(),
                    texts, "quote-unanswered", days, quote);
        }
        List<UUID> managers = second.isEmpty() ? List.of() : salesStaff.activeSalesManagers();
        for (SalesFollowUps.UnansweredQuote quote : second) {
            SalesRecipients.Recipients owner = sales.of(quote.customerId());
            Set<UUID> to = new LinkedHashSet<>(owner.userIds());
            to.addAll(managers);
            told += post(new ArrayList<>(to), owner.needsAssignment(), texts, "quote-unanswered-again", days * 2,
                    quote);
        }
        if (told > 0) {
            log.info("Quote follow-up: {} quote(s) unanswered, {} of them still unanswered at twice the line, {} "
                    + "notice(s) posted", first.size(), second.size(), told);
        }
        return new Reminded(first.size(), second.size(), told);
    }

    private int post(List<UUID> to, boolean needsAssignment, ResourceBundle texts, String stage, long days,
                     SalesFollowUps.UnansweredQuote quote) {
        String key = "%s:%s:r%d".formatted(stage, quote.quoteId(), quote.revision());
        if (to.isEmpty()) {
            log.warn("{}: the customer has no active owner and no Sales Manager or admin is active - nobody was told",
                    key);
            return 0;
        }
        String body = texts.getString("inbox.sales.follow-up." + stage + ".body").formatted(quote.quoteNumber(),
                DAY.format(BusinessCalendar.date(quote.sentAt())), WHEN.format(quote.validUntil()));
        if (needsAssignment) {
            body = body + "\n" + texts.getString("inbox.sales.needs-assignment");
        }
        return inbox.post(to, new InboxMessage(SalesFollowUpService.CATEGORY, InboxSeverity.WARN,
                texts.getString("inbox.sales.follow-up." + stage + ".title").formatted(quote.quoteNumber(), days),
                body, "/admin/quotes/" + quote.quoteId(), "QUOTE", quote.quoteId().toString(), key));
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }
}
