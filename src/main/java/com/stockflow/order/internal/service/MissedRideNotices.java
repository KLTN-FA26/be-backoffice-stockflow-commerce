package com.stockflow.order.internal.service;

import com.stockflow.contracts.RedeliveryWithdrawn;
import com.stockflow.notification.api.Inbox;
import com.stockflow.notification.api.InboxMessage;
import com.stockflow.notification.api.InboxSeverity;
import com.stockflow.order.internal.domain.DeliveryFailureCase;
import com.stockflow.order.internal.domain.DeliveryFailureCases;
import com.stockflow.order.internal.domain.Order;
import com.stockflow.order.internal.domain.OrderId;
import com.stockflow.order.internal.domain.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.UUID;

/**
 * WF-05 redelivery round 4: Sales hear in their inbox that goods riding with a batch missed the ride and their decision
 * was withdrawn ({@code OrderServiceImpl.withdrawMissedRides}). Round 5 m5-5: after the commit, not in the departing
 * vehicle's transaction - an inbox that failed there (a recipient the post refuses) would have rolled the vehicle's
 * departure back. Delivered at least once through the event publication registry; the inbox's dedupe key keeps a
 * second delivery from posting twice.
 *
 * <p>{@code RedeliveryWithdrawn} is also published when Sales withdraw a decision themselves; only the case whose last
 * withdrawal is this event's, for a missed ride, is told of.</p>
 */
@Component
class MissedRideNotices {

    private static final Logger log = LoggerFactory.getLogger(MissedRideNotices.class);

    private static final ResourceBundle VIETNAMESE = ResourceBundle.getBundle("i18n.messages",
            Locale.forLanguageTag("vi"));

    private final DeliveryFailureCases cases;
    private final OrderRepository orders;
    private final SalesRecipients recipients;
    private final Inbox inbox;

    MissedRideNotices(DeliveryFailureCases cases, OrderRepository orders, SalesRecipients recipients, Inbox inbox) {
        this.cases = cases;
        this.orders = orders;
        this.recipients = recipients;
        this.inbox = inbox;
    }

    @ApplicationModuleListener
    public void on(RedeliveryWithdrawn event) {
        DeliveryFailureCase failure = cases.find(event.caseId()).orElse(null);
        if (failure == null || failure.withdrawnReason() != DeliveryFailureCase.WithdrawnReason.MISSED_RIDE
                || failure.withdrawnAt() == null || event.withdrawnAt() == null
                || !failure.withdrawnAt().truncatedTo(ChronoUnit.MILLIS)
                        .equals(event.withdrawnAt().truncatedTo(ChronoUnit.MILLIS))) {
            return;
        }
        Order order = orders.findById(new OrderId(event.orderId())).orElse(null);
        if (order == null) {
            return;
        }
        List<UUID> told = recipients.chooser().of(order.customerId()).userIds();
        if (told.isEmpty()) {
            log.warn("Order {}: nobody to tell of the missed ride", order.orderNumber());
            return;
        }
        inbox.post(told, new InboxMessage("SALES_DELIVERY_FAILURE", InboxSeverity.WARN,
                VIETNAMESE.getString("inbox.sales.deliveryFailure.missedRide.title")
                        .formatted(order.orderNumber().value()),
                VIETNAMESE.getString("inbox.sales.deliveryFailure.missedRide.body").formatted(failure.receiptNumber(),
                        order.orderNumber().value()),
                "/admin/orders/" + order.id().value(), "DELIVERY_FAILURE_CASE", failure.id().toString(),
                "missed-ride:" + failure.id() + ":" + failure.withdrawnAt().truncatedTo(ChronoUnit.MILLIS)));
    }
}
