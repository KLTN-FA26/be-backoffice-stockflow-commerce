package com.stockflow.notification.internal.service;

import com.stockflow.common.logging.LogSafe;
import com.stockflow.contracts.RouteChangeCosted;
import com.stockflow.contracts.RouteChangeDecided;
import com.stockflow.contracts.RouteChangeRequested;
import com.stockflow.identity.api.StaffContact;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.notification.api.SalesAudiences.SalesAudience;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.UUID;

/**
 * Tells whoever acts next on a route change (quote rework 18/12, HOP-DONG-API §13), in the in-app inbox; the message's
 * category is the kind the back office reads:
 * <ul>
 *   <li>{@code ROUTE_CHANGE_REQUESTED}: the coordinator asked - the Accountants, holders of {@value #ACCOUNTANT};</li>
 *   <li>{@code ROUTE_CHANGE_AWAITING_APPROVAL}: a costing raised a cost - the Sales Managers, holders of
 *       {@value #APPROVER};</li>
 *   <li>{@code ROUTE_CHANGE_DECIDED}: applied (at the costing or by approval) or rejected - the coordinators, holders of
 *       {@value #ASKER}, and the Accountants; and, when an order exists, the Sales who look after it - told only that
 *       the order's route changed, no producer named (D10).</li>
 * </ul>
 *
 * <p>System text only - the request's number, never a customer's name, a producer or a cost. One message per person per
 * fact ({@code route-change:<id>:<fact>}): a redelivered event tells nobody twice.</p>
 */
@Component
class RouteChangeNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(RouteChangeNotificationListener.class);

    /** Who costs a change: the Accountant (and the System Admin). */
    static final String ACCOUNTANT = "production-route-changes:UPDATE";
    /** Who decides a change whose cost rose: the Sales Manager (and the System Admin). */
    static final String APPROVER = "production-route-changes:APPROVE";
    /** Who asks: the Production Coordinator (and the System Admin). */
    static final String ASKER = "production-route-changes:CREATE";
    /** The back office's screen of one change. */
    static final String LINK = "/admin/production/route-changes/";
    /** What Sales open: the order, whose route changed. */
    static final String ORDER_LINK = "/admin/orders/";
    static final String SOURCE = "ROUTE_CHANGE";

    private static final Locale VI = Locale.forLanguageTag("vi");

    private final StaffDirectory staff;
    private final SalesNotices sales;
    private final Inbox inbox;

    RouteChangeNotificationListener(StaffDirectory staff, SalesNotices sales, Inbox inbox) {
        this.staff = staff;
        this.sales = sales;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(RouteChangeRequested event) {
        post(holders(ACCOUNTANT), requested(event), "Route change " + event.routeChangeRequestId() + " asked");
    }

    @ApplicationModuleListener
    public void on(RouteChangeCosted event) {
        if (!event.costRose()) {
            return;
        }
        post(holders(APPROVER), awaitingApproval(event), "Route change " + event.routeChangeRequestId() + " costed");
    }

    @ApplicationModuleListener
    public void on(RouteChangeDecided event) {
        Set<UUID> staffRecipients = new LinkedHashSet<>(holders(ASKER));
        staffRecipients.addAll(holders(ACCOUNTANT));
        post(List.copyOf(staffRecipients), decided(event), "Route change " + event.routeChangeRequestId() + " decided");
        if (event.orderId() != null && "APPLIED".equals(event.outcome())) {
            SalesAudience audience = sales.audiences().ofOrder(event.orderId()).orElse(null);
            if (audience != null && !audience.needsAssignment()) {
                Set<UUID> salesRecipients = new LinkedHashSet<>(audience.userIds());
                salesRecipients.removeAll(staffRecipients);
                post(List.copyOf(salesRecipients), orderRouteChanged(event), "Route change "
                        + event.routeChangeRequestId() + " told to Sales");
            }
        }
    }

    private List<UUID> holders(String permission) {
        return staff.activeHolders(permission, null).stream().map(StaffContact::userId).filter(Objects::nonNull)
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

    // ---- messages (static: a unit test can read them) ---------------------------------------------------------------

    static InboxMessage requested(RouteChangeRequested event) {
        return message("ROUTE_CHANGE_REQUESTED", InboxSeverity.INFO, event.routeChangeRequestId(),
                texts().getString("inbox.route-change.requested.title").formatted(event.requestNumber()), "requested",
                LINK + event.routeChangeRequestId());
    }

    static InboxMessage awaitingApproval(RouteChangeCosted event) {
        return message("ROUTE_CHANGE_AWAITING_APPROVAL", InboxSeverity.WARN, event.routeChangeRequestId(),
                texts().getString("inbox.route-change.awaiting-approval.title").formatted(event.requestNumber()),
                "awaiting-approval", LINK + event.routeChangeRequestId());
    }

    static InboxMessage decided(RouteChangeDecided event) {
        return message("ROUTE_CHANGE_DECIDED", InboxSeverity.INFO, event.routeChangeRequestId(),
                texts().getString("APPLIED".equals(event.outcome()) ? "inbox.route-change.applied.title"
                        : "inbox.route-change.rejected.title").formatted(event.requestNumber()),
                "decided", LINK + event.routeChangeRequestId());
    }

    static InboxMessage orderRouteChanged(RouteChangeDecided event) {
        return message("ROUTE_CHANGE_DECIDED", InboxSeverity.INFO, event.routeChangeRequestId(),
                texts().getString("inbox.route-change.order-changed.title").formatted(event.requestNumber()),
                "decided:sales", ORDER_LINK + event.orderId());
    }

    private static InboxMessage message(String kind, InboxSeverity severity, UUID id, String title, String fact,
                                        String link) {
        return new InboxMessage(kind, severity, CostNotificationListener.fit(title), null, link, SOURCE, id.toString(),
                "route-change:%s:%s".formatted(id, fact));
    }

    private static ResourceBundle texts() {
        return ResourceBundle.getBundle("i18n.messages", VI);
    }
}
