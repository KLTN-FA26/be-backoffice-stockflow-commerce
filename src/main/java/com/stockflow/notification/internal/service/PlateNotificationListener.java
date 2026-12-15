package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.PlateSetExpiring;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * "Khuôn sắp hết hạn lưu" (LUONG-NGHIEP-VU 4.4; KE-HOACH 3.11; B3.4), in the in-app inbox, when a kept plate set's
 * storage period ends within the plate setting's notice days ({@link PlateSetExpiring}):
 * <ul>
 *   <li>the Production Coordinator - the active holders of {@value #COORDINATOR} - to answer "Vẫn dùng được" before
 *       the day, or have the remake ready;</li>
 *   <li>the customer's Sales - whoever looks after the customer today ({@link SalesNotices}; with no active owner, the
 *       managers, the notice marked "cần phân công") - to ask the customer to reorder before the plates must be paid
 *       for again.</li>
 * </ul>
 *
 * <p><b>No cost in what Sales read</b>, nor in what the coordinator reads: SKUs, the last day and the days left only -
 * system text, never a customer's name. One message per person per set and period
 * ({@code plate-set-expiring:<set>:<keepUntil>:<role>}): a redelivered event, or the same period announced again,
 * tells nobody twice; an extension gives a new last day, a new period, told again.</p>
 */
@Component
class PlateNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(PlateNotificationListener.class);

    static final String CATEGORY = "PLATE";
    /** Who looks after the plate sets: the Production Coordinator (and the System Admin). */
    static final String COORDINATOR = "production-plate-sets:UPDATE";
    static final String PLATES_LINK = "/admin/plate-sets";
    static final String QUOTES_LINK = "/admin/quotes";

    private static final Locale VI = Locale.forLanguageTag("vi");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    private final StaffDirectory staff;
    private final SalesNotices sales;
    private final Inbox inbox;

    PlateNotificationListener(StaffDirectory staff, SalesNotices sales, Inbox inbox) {
        this.staff = staff;
        this.sales = sales;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(PlateSetExpiring event) {
        String what = "Plate set " + event.plateSetId() + " kept until " + event.keepUntil();
        post(staff.activeHolders(COORDINATOR, null).stream().map(StaffContact::userId).filter(Objects::nonNull)
                .distinct().toList(), coordinator(event), what + " (coordinator)");
        if (event.customerId() == null) {
            log.warn("{}: no customer owns its SKUs; no salesperson to tell", what);
            return;
        }
        SalesAudience audience = sales.audiences().ofCustomer(event.customerId()).orElse(null);
        if (audience == null || audience.userIds().isEmpty()) {
            log.warn("{}: nobody looks after the customer and no manager is active", what);
            return;
        }
        post(audience.userIds(), SalesNotices.marked(salesperson(event), audience.needsAssignment()),
                what + " (Sales)");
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

    /** The coordinator: which SKUs, until when, how many days are left. */
    static InboxMessage coordinator(PlateSetExpiring event) {
        return new InboxMessage(CATEGORY, InboxSeverity.WARN, texts().getString("inbox.plate.expiring.coordinator.title")
                .formatted(skus(event), DAY.format(event.keepUntil()), daysLeft(event)), null,
                PLATES_LINK + "/" + event.plateSetId(), "PLATE_SET", event.plateSetId().toString(),
                dedupeKey(event, "coordinator"));
    }

    /** Sales: the same day, and the reason to call the customer. No cost word, no figure. */
    static InboxMessage salesperson(PlateSetExpiring event) {
        return new InboxMessage(CATEGORY, InboxSeverity.INFO, texts().getString("inbox.plate.expiring.sales.title")
                .formatted(skus(event), DAY.format(event.keepUntil())), null, QUOTES_LINK, "PLATE_SET",
                event.plateSetId().toString(), dedupeKey(event, "sales"));
    }

    static String dedupeKey(PlateSetExpiring event, String role) {
        return "plate-set-expiring:%s:%s:%s".formatted(event.plateSetId(), event.keepUntil(), role);
    }

    private static long daysLeft(PlateSetExpiring event) {
        return Math.max(0, ChronoUnit.DAYS.between(event.day(), event.keepUntil()));
    }

    /** The SKUs, kept short enough for a title. */
    private static String skus(PlateSetExpiring event) {
        if (event.skus().isEmpty()) {
            return "-";
        }
        String first = LogSafe.text(event.skus().get(0));
        return event.skus().size() == 1 ? first
                : texts().getString("inbox.plate.expiring.skus").formatted(first, event.skus().size() - 1);
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", VI);
    }
}
