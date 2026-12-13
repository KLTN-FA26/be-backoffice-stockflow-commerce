package com.stockflow.notification.internal.service;

import com.stockflow.contracts.DesignBatchSubmittedForReview;
import com.stockflow.contracts.DesignsForwardedForReview;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Tells the staff that a customer's designs wait for them (kltn-docs 12 §4.10; design-3d-print plan §11): a submitted
 * round goes to whoever looks after the customer today - its owner or the owner's cover, else the Sales Managers,
 * marked "cần phân công" ({@link SalesNotices}) - and the designs Sales forward go to the holders of
 * {@value #REVIEWERS}, system-wide (permissions, not role names), with a line to the customer that their designs went
 * on. Designs are submitted only through their project, so there is one notice per round, and one per forward.
 *
 * <p>Delivered as every staff notice ({@link StaffNotices}): in-app first, one inbox row per person per round or
 * forward, then e-mail best effort to the people newly told, so a redelivered event tells nobody twice. System text
 * only: a count, never a design's name, which the customer typed.</p>
 */
@Component
class DesignReviewNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(DesignReviewNotificationListener.class);

    static final String CATEGORY = "DESIGN_REVIEW";
    /** Who reviews a customer's design (DesignReviewController). */
    static final String REVIEWERS = "design-designs:APPROVE";

    private final NotificationSender sender;
    private final StaffDirectory staff;
    private final StaffNotices notices;
    private final SalesNotices sales;
    private final Inbox inbox;

    DesignReviewNotificationListener(NotificationSender sender, StaffDirectory staff, StaffNotices notices,
                                     SalesNotices sales, Inbox inbox) {
        this.sender = sender;
        this.staff = staff;
        this.notices = notices;
        this.sales = sales;
        this.inbox = inbox;
    }

    /** A project's designs submitted together: one notice to Sales for the round (plan §11.2 rule 1). */
    @ApplicationModuleListener
    public void on(DesignBatchSubmittedForReview event) {
        SalesAudience audience = sales.audiences().ofCustomer(event.customerId()).orElse(null);
        List<StaffContact> recipients = audience == null ? List.of() : sales.contacts(audience);
        if (recipients.isEmpty()) {
            log.warn("Review round {} waits for Sales, but nobody looks after the customer and no manager is active; "
                    + "nobody was notified", event.roundId());
            return;
        }
        InboxMessage message = SalesNotices.marked(salesMessage(event), audience.needsAssignment());
        int told = notices.deliver(recipients, message, emails -> sender.sendStaffNotice(emails, message,
                "staff_design_review"));
        log.info("Review round {} of {} designs waits for Sales: {} account(s){}, {} newly told", event.roundId(),
                event.designIds().size(), recipients.size(),
                audience.needsAssignment() ? " (the customer needs an owner)" : "", told);
    }

    /** Designs Sales forwarded: the reviewers are told, and the customer that their designs went on. */
    @ApplicationModuleListener
    public void on(DesignsForwardedForReview event) {
        if (event.ownerUserId() != null) {
            inbox.post(List.of(event.ownerUserId()), customerMessage(event));
        }
        List<StaffContact> recipients = staff.activeHolders(REVIEWERS, null);
        if (recipients.isEmpty()) {
            log.warn("Review round {} has designs forwarded, but nobody active holds {}; nobody was notified",
                    event.roundId(), REVIEWERS);
            return;
        }
        InboxMessage message = message(event);
        int told = notices.deliver(recipients, message, emails -> sender.sendStaffNotice(emails, message,
                "staff_design_review"));
        log.info("Review round {}: {} designs forwarded, {} reviewer(s), {} newly told", event.roundId(),
                event.designIds().size(), recipients.size(), told);
    }

    static InboxMessage salesMessage(DesignBatchSubmittedForReview event) {
        ResourceBundle texts = texts();
        int designs = event.designIds().size();
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, texts.getString("inbox.design.salesBatch.title")
                .formatted(designs), texts.getString("inbox.design.salesBatch.body").formatted(designs),
                "/admin/design-sales-reviews/" + event.roundId(), "DESIGN_REVIEW_ROUND", event.roundId().toString(),
                "design-sales-review-round:" + event.roundId());
    }

    static InboxMessage message(DesignsForwardedForReview event) {
        ResourceBundle texts = texts();
        int designs = event.designIds().size();
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, texts.getString("inbox.design.batch.title")
                .formatted(designs), texts.getString("inbox.design.batch.body").formatted(designs),
                "/admin/design-review-rounds/" + event.roundId(), "DESIGN_REVIEW_ROUND", event.roundId().toString(),
                // Sales may forward a round's designs in several steps: each is news.
                "design-review-round:%s:%d".formatted(event.roundId(), event.forwardedAt().toEpochMilli()));
    }

    static InboxMessage customerMessage(DesignsForwardedForReview event) {
        ResourceBundle texts = texts();
        int designs = event.designIds().size();
        return new InboxMessage(DesignDecisionNotificationListener.CATEGORY, InboxSeverity.INFO,
                texts.getString("inbox.design.forwarded.title").formatted(designs),
                texts.getString("inbox.design.forwarded.body").formatted(designs),
                "/design-projects/" + event.projectId(), "DESIGN_PROJECT", event.projectId().toString(),
                "design-forwarded:%s:%d".formatted(event.roundId(), event.forwardedAt().toEpochMilli()));
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", Locale.forLanguageTag("vi"));
    }
}
