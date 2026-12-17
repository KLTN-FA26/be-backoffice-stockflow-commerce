package com.stockflow.notification.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.CostRequestDueSoon;
import com.stockflow.contracts.CostRequestOpened;
import com.stockflow.contracts.CostRequestOverdue;
import com.stockflow.contracts.CostSheetDigestDue;
import com.stockflow.contracts.CostSheetPublished;
import com.stockflow.contracts.CostSheetsExpiring;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Tells whoever acts next on a cost (ADR-0021; KE-HOACH 3.2c, 3.6; BR-Q20, BR-Q22; B2.6), in the in-app inbox:
 * <ul>
 *   <li>a pricing request opened, is due soon (two hours before) or is overdue: the Accountant - the active holders of
 *       {@value #ACCOUNTANT}; an overdue one also the Sales Managers (else the System Admins), who watch the queue;</li>
 *   <li>a cost sheet was saved: the customer's Sales - whoever looks after the customer today ({@link SalesNotices}) -
 *       are told the SKU "has a price now", or, when the SKU's request still waits for some counts, which counts still
 *       wait; when the sheet is a revision's copy of its parent SKU's, the Accountant is
 *       told it was copied, to check it;</li>
 *   <li>cost sheets expire soon: the Accountant, one notice a day listing them, those in use first;</li>
 *   <li>the daily digest: the Sales Managers, one notice a day listing the sheets saved, each with "Giữ như bảng
 *       trước?" when the sheet it replaced had a band of its own.</li>
 * </ul>
 *
 * <p><b>The Sales Manager gets no notice per sheet</b> (owner decision 2026-12-15, KE-HOACH T4): the sheets of a day
 * come in the one digest. So "has a price now" is not sent when the customer has no salesperson and the Sales audience
 * would be the managers ("cần phân công") - the digest tells them. The price review below the floor is another
 * listener's and stays immediate.</p>
 *
 * <p><b>What Sales read carries no cost</b>: "has a price now" names the SKU only - never "giá vốn", a cost or a margin.
 * System text only - SKUs, counts and dates; never a customer's name. One message per person per fact
 * ({@code cost-request:<id>:<step>}, {@code cost-sheet:<id>:<who>}, {@code cost-sheets-expiring:<day>},
 * {@code cost-sheet-digest:<day>}): a redelivered event tells nobody twice.</p>
 */
@Component
class CostNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(CostNotificationListener.class);

    static final String CATEGORY = "COST";
    /** Who enters a cost: the Accountant (and the System Admin). */
    static final String ACCOUNTANT = "sales-cost-sheets:CREATE";
    static final String QUEUE_LINK = "/admin/cost-requests";
    static final String SHEETS_LINK = "/admin/cost-sheets";
    static final String QUOTES_LINK = "/admin/quotes";

    private static final Locale VI = Locale.forLanguageTag("vi");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm dd/MM")
            .withZone(BusinessCalendar.ZONE);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private final StaffDirectory staff;
    private final SalesNotices sales;
    private final Inbox inbox;

    CostNotificationListener(StaffDirectory staff, SalesNotices sales, Inbox inbox) {
        this.staff = staff;
        this.sales = sales;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(CostRequestOpened event) {
        post(accountants(), opened(event), "Cost request " + event.costRequestId() + " opened");
    }

    @ApplicationModuleListener
    public void on(CostRequestDueSoon event) {
        post(accountants(), dueSoon(event), "Cost request " + event.costRequestId() + " due soon");
    }

    @ApplicationModuleListener
    public void on(CostRequestOverdue event) {
        Set<UUID> recipients = new LinkedHashSet<>(accountants());
        recipients.addAll(sales.managers());
        post(List.copyOf(recipients), overdue(event), "Cost request " + event.costRequestId() + " overdue");
    }

    @ApplicationModuleListener
    public void on(CostSheetPublished event) {
        if (tellsSales(event)) {
            SalesAudience audience = sales.audiences().ofCustomer(event.customerId()).orElse(null);
            if (audience == null || audience.needsAssignment()) {
                log.info("Cost sheet {}: the customer has no salesperson; the managers' digest tells them",
                        event.costSheetId());
            } else {
                post(audience.userIds(), event.stillMissingCartons().isEmpty() ? priced(event) : partlyPriced(event),
                        "Cost sheet " + event.costSheetId() + " (Sales)");
            }
        }
        if ("COPIED_FROM_PARENT".equals(event.origin())) {
            post(accountants(), copied(event), "Cost sheet " + event.costSheetId() + " copied");
        }
    }

    @ApplicationModuleListener
    public void on(CostSheetsExpiring event) {
        if (event.sheets().isEmpty()) {
            return;
        }
        post(accountants(), expiring(event), "Cost sheets expiring on " + event.day());
    }

    @ApplicationModuleListener
    public void on(CostSheetDigestDue event) {
        if (event.sheets().isEmpty()) {
            return;
        }
        post(sales.managers(), digest(event), "Cost sheet digest of " + event.day());
    }

    /**
     * Sales are told a SKU has a price when that is news: a sheet entered or copied, or an extension that answered a
     * pricing request (an expired sheet renewed for a quote). A routine extension of a sheet still in force changes no
     * price Sales could not already use.
     */
    static boolean tellsSales(CostSheetPublished event) {
        return !"EXTENDED".equals(event.origin()) || !event.fulfilledRequestIds().isEmpty();
    }

    private List<UUID> accountants() {
        return staff.activeHolders(ACCOUNTANT, null).stream().map(StaffContact::userId).filter(Objects::nonNull)
                .distinct().toList();
    }

    private void post(List<UUID> recipients, InboxMessage message, String what) {
        if (recipients.isEmpty()) {
            log.warn("{}: nobody is to be told", what);
            return;
        }
        int told = inbox.post(recipients, message);
        log.info("{}: {} recipient(s), {} newly told", LogSafe.text(what), recipients.size(), told);
    }

    // ---- messages (static: the unit test reads them) ------------------------------------------------------------

    static InboxMessage opened(CostRequestOpened event) {
        return request(event.costRequestId(), "opened", InboxSeverity.INFO, texts()
                .getString("inbox.cost.request.opened.title").formatted(sku(event.sku()), counts(event.cartons()),
                        time(event.dueAt())));
    }

    static InboxMessage dueSoon(CostRequestDueSoon event) {
        return request(event.costRequestId(), "due-soon", InboxSeverity.WARN, texts()
                .getString("inbox.cost.request.due-soon.title").formatted(sku(event.sku()), time(event.dueAt())));
    }

    static InboxMessage overdue(CostRequestOverdue event) {
        return request(event.costRequestId(), "overdue", InboxSeverity.WARN, texts()
                .getString("inbox.cost.request.overdue.title").formatted(sku(event.sku()), time(event.dueAt())));
    }

    /** What Sales read: the SKU has a price. No cost word, no figure. */
    static InboxMessage priced(CostSheetPublished event) {
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, fit(texts().getString("inbox.cost.sheet.priced.title")
                .formatted(sku(event.sku()))), null, QUOTES_LINK, "CUSTOMER_SKU", sku(event.sku()),
                "cost-sheet:%s:sales".formatted(event.costSheetId()));
    }

    /**
     * What Sales read when the sheet prices some counts and the SKU's request still waits for others (SOAT-CODE-3 #7):
     * not "the quote can be sent" - a quote at those counts is still refused. Counts only, no cost word, no figure.
     */
    static InboxMessage partlyPriced(CostSheetPublished event) {
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, fit(texts()
                .getString("inbox.cost.sheet.partly-priced.title").formatted(sku(event.sku()),
                        counts(event.stillMissingCartons()))), null, QUOTES_LINK, "CUSTOMER_SKU", sku(event.sku()),
                "cost-sheet:%s:sales".formatted(event.costSheetId()));
    }

    static InboxMessage copied(CostSheetPublished event) {
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, fit(texts().getString("inbox.cost.sheet.copied.title")
                .formatted(event.sourceSku() == null ? "-" : sku(event.sourceSku()), sku(event.sku()))), null,
                SHEETS_LINK + "/" + event.costSheetId(), "COST_SHEET", event.costSheetId().toString(),
                "cost-sheet:%s:copied".formatted(event.costSheetId()));
    }

    static InboxMessage expiring(CostSheetsExpiring event) {
        ResourceBundle texts = texts();
        String inUse = texts.getString("inbox.cost.sheets.expiring.in-use");
        List<String> lines = event.sheets().stream()
                .sorted(Comparator.comparing((CostSheetsExpiring.Sheet s) -> !s.inUse())
                        .thenComparing(CostSheetsExpiring.Sheet::validUntil,
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(CostSheetsExpiring.Sheet::sku, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(s -> texts.getString("inbox.cost.sheets.expiring.line").formatted(sku(s.sku()),
                        s.validUntil() == null ? "-" : DAY.format(s.validUntil())) + (s.inUse() ? " (" + inUse + ")" : ""))
                .toList();
        return new InboxMessage(CATEGORY, InboxSeverity.WARN, texts.getString("inbox.cost.sheets.expiring.title")
                .formatted(event.sheets().size()), body(texts, lines), SHEETS_LINK, "COST_SHEETS",
                event.day().toString(), "cost-sheets-expiring:%s".formatted(event.day()));
    }

    static InboxMessage digest(CostSheetDigestDue event) {
        ResourceBundle texts = texts();
        String keep = texts.getString("inbox.cost.digest.keep-band");
        List<String> lines = event.sheets().stream().map(s -> sku(s.sku()) + " (" + origin(texts, s.origin()) + ")"
                + (s.previousOverride() && !"EXTENDED".equals(s.origin()) ? " - " + keep : "")).toList();
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, texts.getString("inbox.cost.digest.title")
                .formatted(DAY.format(event.day()), event.sheets().size()), body(texts, lines), SHEETS_LINK,
                "COST_SHEETS", event.day().toString(), "cost-sheet-digest:%s".formatted(event.day()));
    }

    private static InboxMessage request(UUID id, String step, InboxSeverity severity, String title) {
        return new InboxMessage(CATEGORY, severity, fit(title), null, QUEUE_LINK, "COST_REQUEST", id.toString(),
                "cost-request:%s:%s".formatted(id, step));
    }

    /** At most this many carton counts are named in a title; the rest are counted ("+3"). */
    static final int COUNTS_SHOWN = 5;

    /**
     * Carton counts as a title names them: the first {@value #COUNTS_SHOWN}, then how many more - a request may ask
     * twenty counts of any size, and a title has {@link InboxMessage#TITLE_MAX} characters (SOAT-CODE-3 #8).
     */
    static String counts(List<Integer> cartons) {
        String shown = cartons.stream().limit(COUNTS_SHOWN).map(String::valueOf).collect(Collectors.joining(", "));
        return cartons.size() > COUNTS_SHOWN ? shown + " +" + (cartons.size() - COUNTS_SHOWN) : shown;
    }

    /**
     * A title cut to {@link InboxMessage#TITLE_MAX}: a notice that cannot be built would leave the publication
     * incomplete and tell nobody, retried for ever.
     */
    static String fit(String title) {
        return title.length() <= InboxMessage.TITLE_MAX ? title
                : title.substring(0, InboxMessage.TITLE_MAX - 1) + "\u2026";
    }

    private static String origin(ResourceBundle texts, String origin) {
        String key = "inbox.cost.digest.origin." + origin;
        return origin != null && texts.containsKey(key) ? texts.getString(key) : LogSafe.text(String.valueOf(origin));
    }

    /** One line per item, cut before the body's limit with "... và N mã khác". */
    static String body(ResourceBundle texts, List<String> lines) {
        String more = texts.getString("inbox.cost.more");
        List<String> kept = new ArrayList<>();
        int length = 0;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            int left = lines.size() - i - 1;
            // Room for this line, and for the "more" line should a later one not fit.
            int reserve = left == 0 ? 0 : more.formatted(left).length() + 1;
            if (length + line.length() + 1 + reserve > InboxMessage.BODY_MAX) {
                kept.add(more.formatted(lines.size() - i));
                break;
            }
            kept.add(line);
            length += line.length() + 1;
        }
        return String.join("\n", kept);
    }

    private static String sku(String sku) {
        return LogSafe.text(sku);
    }

    private static String time(Instant at) {
        return at == null ? "-" : TIME.format(at);
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", VI);
    }
}
