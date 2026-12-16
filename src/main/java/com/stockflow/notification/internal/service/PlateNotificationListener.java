package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.PlateFeeReleased;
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
 *
 * <p><b>A plate fee given back</b> (SOAT-CODE-8 BLOCKER, coordinator choice C1; {@link PlateFeeReleased}): an order
 * cancelled before production gave back the fee of a making other live orders print with. At once, the Sales of each
 * of those orders and the Sales Managers are told: the plates are made (or will be) with no order paying for them, the
 * next quote or supplement of these SKUs carries the fee again, and until then the company bears it. No cost, no
 * figure. One message per person, set, cancelled order and order told
 * ({@code plate-fee-released:<set>:<cancelled order>:<order|managers>}): a redelivered event tells nobody twice.</p>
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

    @ApplicationModuleListener
    public void on(PlateFeeReleased event) {
        String what = "Plate fee of set " + event.plateSetId() + " given back by order " + event.cancelledOrderId();
        for (PlateFeeReleased.OrderRef order : event.ordersNeeding()) {
            SalesAudience audience = sales.audiences().ofOrder(order.orderId()).orElse(null);
            if (audience == null || audience.userIds().isEmpty()) {
                log.warn("{}: nobody looks after order {}", what, order.orderId());
                continue;
            }
            post(audience.userIds(), SalesNotices.marked(feeReleased(event, order), audience.needsAssignment()),
                    what + " (Sales of " + order.orderId() + ")");
        }
        post(sales.managers(), feeReleasedManagers(event), what + " (managers)");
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

    /** Sales of an order printing with the plates: which plates, which cancelled order, what to do. No figure. */
    static InboxMessage feeReleased(PlateFeeReleased event, PlateFeeReleased.OrderRef order) {
        return new InboxMessage(CATEGORY, InboxSeverity.WARN, texts().getString("inbox.plate.feeReleased.sales.title")
                .formatted(skus(event.skus()), LogSafe.text(event.cancelledOrderNumber()),
                        LogSafe.text(order.orderNumber())),
                texts().getString("inbox.plate.feeReleased.body"), "/admin/orders/" + order.orderId(), "PLATE_SET",
                event.plateSetId().toString(), "plate-fee-released:%s:%s:%s".formatted(event.plateSetId(),
                        event.cancelledOrderId(), order.orderId()));
    }

    /** The Sales Managers: the same, with every order printing with the plates. */
    static InboxMessage feeReleasedManagers(PlateFeeReleased event) {
        String orders = String.join(", ", event.ordersNeeding().stream()
                .map(o -> LogSafe.text(o.orderNumber())).toList());
        return new InboxMessage(CATEGORY, InboxSeverity.WARN, texts().getString("inbox.plate.feeReleased.manager.title")
                .formatted(skus(event.skus()), LogSafe.text(event.cancelledOrderNumber()), orders),
                texts().getString("inbox.plate.feeReleased.body"), PLATES_LINK + "/" + event.plateSetId(), "PLATE_SET",
                event.plateSetId().toString(), "plate-fee-released:%s:%s:managers".formatted(event.plateSetId(),
                        event.cancelledOrderId()));
    }

    static String dedupeKey(PlateSetExpiring event, String role) {
        return "plate-set-expiring:%s:%s:%s".formatted(event.plateSetId(), event.keepUntil(), role);
    }

    private static long daysLeft(PlateSetExpiring event) {
        return Math.max(0, ChronoUnit.DAYS.between(event.day(), event.keepUntil()));
    }

    /** The SKUs, kept short enough for a title. */
    private static String skus(PlateSetExpiring event) {
        return skus(event.skus());
    }

    private static String skus(List<String> skus) {
        if (skus.isEmpty()) {
            return "-";
        }
        String first = LogSafe.text(skus.get(0));
        return skus.size() == 1 ? first
                : texts().getString("inbox.plate.expiring.skus").formatted(first, skus.size() - 1);
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", VI);
    }
}
