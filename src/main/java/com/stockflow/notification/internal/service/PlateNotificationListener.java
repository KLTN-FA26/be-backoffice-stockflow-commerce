package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.PlateMakingUnpaid;
import com.stockflow.contracts.PlatePriceMissing;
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
 * <p><b>A making nobody pays for</b> (QUYET-DINH-16-12 C5; SOAT-CODE-8 BLOCKER, SOAT-CODE-12 F1, F5, F6;
 * {@link PlateMakingUnpaid}): live orders print with, or made, plates whose making the customer still owes and none of
 * them carries - its order was cancelled before production, the making was decided after they were signed, or they
 * were converted while another order carried it. At once, the Sales of each order and the Sales Managers are told: the
 * plates are made (or will be) with no order paying for them, the next quote or supplement of these SKUs carries the
 * fee, and until then the company bears it. No cost, no figure. One message per person, making and order
 * ({@code plate-making-unpaid:<set>:<order>[:managers]}): whichever way the order came to it, and however often, it is
 * told once.</p>
 *
 * <p><b>A print method with no plate price</b> ({@link PlatePriceMissing}): a set was born that the price list cannot
 * price, so the quote of its SKU cannot be sent until the Sales Manager saves one. The Sales Managers are told once per
 * method while its list stays as it is ({@code plate-price-missing:<method>:<last change of the list>}), however many
 * sets are born meanwhile. No figure.</p>
 */
@Component
class PlateNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(PlateNotificationListener.class);

    static final String CATEGORY = "PLATE";
    /** Who looks after the plate sets: the Production Coordinator (and the System Admin). */
    static final String COORDINATOR = "production-plate-sets:UPDATE";
    static final String PLATES_LINK = "/admin/plate-sets";
    static final String QUOTES_LINK = "/admin/quotes";
    static final String PRICES_LINK = "/admin/plate-prices";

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
    public void on(PlateMakingUnpaid event) {
        String what = "Making of plate set " + event.plateSetId() + " owed (" + event.cause() + ")";
        List<UUID> managers = sales.managers();
        for (PlateMakingUnpaid.OrderRef order : event.orders()) {
            SalesAudience audience = sales.audiences().ofOrder(order.orderId()).orElse(null);
            if (audience == null || audience.userIds().isEmpty()) {
                log.warn("{}: nobody looks after order {}", what, order.orderId());
            } else {
                post(audience.userIds(), SalesNotices.marked(makingUnpaid(event, order), audience.needsAssignment()),
                        what + " (Sales of " + order.orderId() + ")");
            }
            post(managers, makingUnpaidManagers(event, order), what + " (managers, " + order.orderId() + ")");
        }
    }

    @ApplicationModuleListener
    public void on(PlatePriceMissing event) {
        post(sales.managers(), priceMissing(event), "Print method " + event.methodCode() + " has no plate price");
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

    /** Sales of an order printing with the plates: which plates, which order, why, what to do. No figure. */
    static InboxMessage makingUnpaid(PlateMakingUnpaid event, PlateMakingUnpaid.OrderRef order) {
        return new InboxMessage(CATEGORY, InboxSeverity.WARN, texts().getString("inbox.plate.makingUnpaid.sales.title")
                .formatted(skus(event.skus()), LogSafe.text(order.orderNumber())), body(event),
                "/admin/orders/" + order.orderId(), "PLATE_SET", event.plateSetId().toString(),
                "plate-making-unpaid:%s:%s".formatted(event.plateSetId(), order.orderId()));
    }

    /** The Sales Managers: the same, for each order, opening the plate set. */
    static InboxMessage makingUnpaidManagers(PlateMakingUnpaid event, PlateMakingUnpaid.OrderRef order) {
        return new InboxMessage(CATEGORY, InboxSeverity.WARN, texts().getString("inbox.plate.makingUnpaid.manager.title")
                .formatted(skus(event.skus()), LogSafe.text(order.orderNumber())), body(event),
                PLATES_LINK + "/" + event.plateSetId(), "PLATE_SET", event.plateSetId().toString(),
                "plate-making-unpaid:%s:%s:managers".formatted(event.plateSetId(), order.orderId()));
    }

    /** The Sales Managers: which method has no price, and what waits for it. No figure. */
    static InboxMessage priceMissing(PlatePriceMissing event) {
        return new InboxMessage(CATEGORY, InboxSeverity.WARN, texts().getString("inbox.plate.priceMissing.title")
                .formatted(LogSafe.text(event.methodName())), texts().getString("inbox.plate.priceMissing.body"),
                PRICES_LINK, "PRINT_METHOD", event.methodCode(), "plate-price-missing:%s:%s".formatted(
                event.methodCode(), event.listChangedAt() == null ? "never" : event.listChangedAt().toEpochMilli()));
    }

    /** Why the making is owed, then what Sales do about it. */
    private static String body(PlateMakingUnpaid event) {
        String why = switch (event.cause()) {
            case CARRIER_CANCELLED -> texts().getString("inbox.plate.makingUnpaid.cause.carrierCancelled")
                    .formatted(LogSafe.text(event.cancelledOrderNumber()));
            case CARRIER_DROPPED -> texts().getString("inbox.plate.makingUnpaid.cause.carrierDropped")
                    .formatted(LogSafe.text(event.cancelledOrderNumber()));
            case ORDER_NEEDS_IT -> texts().getString("inbox.plate.makingUnpaid.cause.orderNeedsIt");
            case ORDER_MADE_IT -> texts().getString("inbox.plate.makingUnpaid.cause.orderMadeIt");
        };
        return why + " " + texts().getString("inbox.plate.makingUnpaid.body");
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
