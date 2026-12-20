package com.stockflow.notification.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.PricingRequestCosted;
import com.stockflow.contracts.PricingRequestCreated;
import com.stockflow.contracts.PricingRequestReturned;
import com.stockflow.contracts.PricingRequestFeasibilityConfirmed;
import com.stockflow.contracts.PricingRequestStepDueSoon;
import com.stockflow.contracts.PricingRequestStepOverdue;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.UUID;

/**
 * Tells whoever acts next on a pricing request (quote rework 18/12, HOP-DONG-API §13), in the in-app inbox; the
 * message's category is the kind the back office reads:
 * <ul>
 *   <li>{@code PRICING_REQUEST_FORWARDED}: Sales confirmed one (or a revision) - the coordinators, holders of
 *       {@value #COORDINATOR};</li>
 *   <li>{@code PRICING_REQUEST_ROUTED} (the category kept from the routing step it replaced): the coordinator confirmed
 *       the request feasible and costs are awaited - the Accountants, holders of {@value #ACCOUNTANT}; a confirmation
 *       whose costs were reused tells nobody here, the costed notice does;</li>
 *   <li>{@code PRICING_REQUEST_COSTED} and {@code PRICING_REQUEST_RETURNED}: Sales - whoever looks after the customer
 *       today ({@link SalesNotices}) and the one who confirmed it; a costed request whose new cost leaves behind a SKU
 *       band an earlier sheet of the same SKU had (D15: a cost typed again is looked at again) also tells the Sales
 *       Managers, naming those SKUs;</li>
 *   <li>{@code PRICING_REQUEST_DUE_SOON} / {@code _OVERDUE}: the holders of the step it waits in; an overdue one also the
 *       Sales Managers, who watch the queues.</li>
 * </ul>
 *
 * <p><b>What Sales read carries no cost</b>: the costed notice names the request only. System text only - numbers and
 * times, never a customer's name or a producer. One message per person per fact
 * ({@code pricing-request:<id>:<fact>}): a redelivered event tells nobody twice.</p>
 */
@Component
class PricingRequestNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(PricingRequestNotificationListener.class);

    /** Who confirms a request feasible: the Production Coordinator (and the System Admin). */
    static final String COORDINATOR = "production-pricing-routes:UPDATE";
    /** Who costs: the Accountant (and the System Admin). */
    static final String ACCOUNTANT = "sales-cost-sheets:CREATE";
    /** The back office's screen of one request, as the other notices of this module link theirs ({@code /admin/...}). */
    static final String LINK = "/admin/pricing-requests/";
    /**
     * The back office's costing screen of one request: what the Accountant is told about opens where the cost is typed,
     * not the request's own page.
     */
    static final String COSTING_LINK = "/admin/cost-sheets/pricing-requests/";
    static final String SOURCE = "PRICING_REQUEST";

    private static final Locale VI = Locale.forLanguageTag("vi");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm dd/MM")
            .withZone(BusinessCalendar.ZONE);

    private final StaffDirectory staff;
    private final SalesNotices sales;
    private final Inbox inbox;

    PricingRequestNotificationListener(StaffDirectory staff, SalesNotices sales, Inbox inbox) {
        this.staff = staff;
        this.sales = sales;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(PricingRequestCreated event) {
        post(holders(COORDINATOR), forwarded(event), "Pricing request " + event.pricingRequestId() + " forwarded");
    }

    @ApplicationModuleListener
    public void on(PricingRequestFeasibilityConfirmed event) {
        if (event.reused()) {
            return;
        }
        post(holders(ACCOUNTANT), routed(event), "Pricing request " + event.pricingRequestId() + " confirmed feasible");
    }

    @ApplicationModuleListener
    public void on(PricingRequestCosted event) {
        post(salesOf(event.customerId(), event.confirmedBy()), costed(event),
                "Pricing request " + event.pricingRequestId() + " costed");
        if (!event.skusWithPreviousOverride().isEmpty()) {
            post(sales.managers(), bandsToReview(event), "Pricing request " + event.pricingRequestId()
                    + " costed (SKU bands)");
        }
    }

    @ApplicationModuleListener
    public void on(PricingRequestReturned event) {
        post(salesOf(event.customerId(), event.confirmedBy()), returned(event),
                "Pricing request " + event.pricingRequestId() + " returned");
    }

    @ApplicationModuleListener
    public void on(PricingRequestStepDueSoon event) {
        post(holders(holderOf(event.step())), dueSoon(event), "Pricing request " + event.pricingRequestId()
                + " due soon");
    }

    @ApplicationModuleListener
    public void on(PricingRequestStepOverdue event) {
        Set<UUID> recipients = new LinkedHashSet<>(holders(holderOf(event.step())));
        recipients.addAll(sales.managers());
        post(List.copyOf(recipients), overdue(event), "Pricing request " + event.pricingRequestId() + " overdue");
    }

    private List<UUID> holders(String permission) {
        return staff.activeHolders(permission, null).stream().map(StaffContact::userId).filter(Objects::nonNull)
                .distinct().toList();
    }

    private List<UUID> salesOf(UUID customerId, UUID confirmedBy) {
        Set<UUID> recipients = new LinkedHashSet<>();
        if (confirmedBy != null) {
            recipients.add(confirmedBy);
        }
        SalesAudience audience = sales.audiences().ofCustomer(customerId).orElse(null);
        if (audience != null && !audience.needsAssignment()) {
            recipients.addAll(audience.userIds());
        }
        return List.copyOf(recipients);
    }

    static String holderOf(String step) {
        return "COSTING".equals(step) ? ACCOUNTANT : COORDINATOR;
    }

    private void post(List<UUID> recipients, InboxMessage message, String what) {
        if (recipients.isEmpty()) {
            log.warn("{}: nobody is to be told", what);
            return;
        }
        int told = inbox.post(recipients, message);
        log.info("{}: {} recipient(s), {} newly told", LogSafe.text(what), recipients.size(), told);
    }

    // ---- messages (static: the unit test reads them) ----------------------------------------------------------------

    static InboxMessage forwarded(PricingRequestCreated event) {
        return message("PRICING_REQUEST_FORWARDED", InboxSeverity.INFO, event.pricingRequestId(),
                texts().getString("inbox.pricing.forwarded.title").formatted(number(event.requestNumber(),
                        event.revisionNo()), time(event.routeDueAt())), "forwarded:" + event.revisionNo());
    }

    static InboxMessage routed(PricingRequestFeasibilityConfirmed event) {
        return message("PRICING_REQUEST_ROUTED", InboxSeverity.INFO, event.pricingRequestId(),
                texts().getString("inbox.pricing.routed.title").formatted(event.requestNumber(),
                        time(event.costDueAt())), "routed", COSTING_LINK);
    }

    static InboxMessage costed(PricingRequestCosted event) {
        return message("PRICING_REQUEST_COSTED", InboxSeverity.INFO, event.pricingRequestId(),
                texts().getString("inbox.pricing.costed.title").formatted(event.requestNumber()), "costed");
    }

    /** What the Sales Manager reads: which SKUs had a band of their own on an earlier cost. SKUs only, no figure. */
    static InboxMessage bandsToReview(PricingRequestCosted event) {
        return message("PRICING_REQUEST_COSTED", InboxSeverity.INFO, event.pricingRequestId(),
                texts().getString("inbox.pricing.costed-bands.title").formatted(event.requestNumber(),
                        String.join(", ", event.skusWithPreviousOverride().stream().map(LogSafe::text).toList())),
                "costed:bands");
    }

    static InboxMessage returned(PricingRequestReturned event) {
        ResourceBundle texts = texts();
        return message("PRICING_REQUEST_RETURNED", InboxSeverity.WARN, event.pricingRequestId(),
                texts.getString("inbox.pricing.returned.title").formatted(event.requestNumber(),
                        step(texts, event.from())), "returned:" + event.at().toEpochMilli());
    }

    static InboxMessage dueSoon(PricingRequestStepDueSoon event) {
        ResourceBundle texts = texts();
        return message("PRICING_REQUEST_DUE_SOON", InboxSeverity.INFO, event.pricingRequestId(),
                texts.getString("inbox.pricing.due-soon.title").formatted(step(texts, event.step()),
                        event.requestNumber(), time(event.dueAt())), "due-soon:" + event.step(), linkOf(event.step()));
    }

    static InboxMessage overdue(PricingRequestStepOverdue event) {
        ResourceBundle texts = texts();
        return message("PRICING_REQUEST_OVERDUE", InboxSeverity.WARN, event.pricingRequestId(),
                texts.getString("inbox.pricing.overdue.title").formatted(step(texts, event.step()),
                        event.requestNumber(), time(event.dueAt())), "overdue:" + event.step(), linkOf(event.step()));
    }

    /** The costing step's notices open the costing screen; the routing step's the request's page. */
    static String linkOf(String step) {
        return "COSTING".equals(step) ? COSTING_LINK : LINK;
    }

    private static InboxMessage message(String kind, InboxSeverity severity, UUID id, String title, String fact) {
        return message(kind, severity, id, title, fact, LINK);
    }

    private static InboxMessage message(String kind, InboxSeverity severity, UUID id, String title, String fact,
                                        String link) {
        return new InboxMessage(kind, severity, CostNotificationListener.fit(title), null, link + id, SOURCE,
                id.toString(), "pricing-request:%s:%s".formatted(id, fact));
    }

    private static String number(String number, int revisionNo) {
        return revisionNo > 1 ? number + "/" + revisionNo : number;
    }

    private static String step(ResourceBundle texts, String step) {
        String key = "inbox.pricing.step." + step;
        return step != null && texts.containsKey(key) ? texts.getString(key) : LogSafe.text(String.valueOf(step));
    }

    private static String time(Instant at) {
        return at == null ? "-" : TIME.format(at);
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", VI);
    }
}
