package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.CostSheetDigestDue;
import com.stockflow.contracts.CostSheetsExpiring;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * Tells whoever looks after the costs what the daily runs found (ADR-0021; KE-HOACH 3.2c T1a, T4), in the in-app inbox:
 * <ul>
 *   <li>cost sheets expire soon: the Accountant - the active holders of {@value #ACCOUNTANT} - one notice a day listing
 *       them, those in use first;</li>
 *   <li>the daily digest: the Sales Managers, one notice a day listing the sheets saved, each with "Giữ như bảng
 *       trước?" when the SKU's earlier sheet had a band of its own the new one does not carry.</li>
 * </ul>
 *
 * <p>Since the quote rework of 18/12 a cost is entered on a pricing request, and who acts next on one is told by
 * {@link PricingRequestNotificationListener}; the per-SKU cost requests and the "has a price now" notice went with the
 * per-SKU sheets (THIET-KE-BE D17). System text only - SKUs and dates; never a customer's name or a cost. One message
 * per person per fact ({@code cost-sheets-expiring:<day>}, {@code cost-sheet-digest:<day>}).</p>
 */
@Component
class CostNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(CostNotificationListener.class);

    static final String CATEGORY = "COST";
    /** Who enters a cost: the Accountant (and the System Admin). */
    static final String ACCOUNTANT = "sales-cost-sheets:CREATE";
    static final String SHEETS_LINK = "/admin/cost-sheets";

    private static final Locale VI = Locale.forLanguageTag("vi");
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

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", VI);
    }
}
