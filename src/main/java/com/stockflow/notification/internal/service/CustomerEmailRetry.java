package com.stockflow.notification.internal.service;

import com.stockflow.common.events.PendingPublicationReader.PendingPublication;
import com.stockflow.common.events.PendingPublicationReader;
import com.stockflow.contracts.EInvoiceErrorNoticeRecorded;
import com.stockflow.contracts.EInvoiceIssued;
import com.stockflow.contracts.EInvoiceMailRequested;
import com.stockflow.contracts.InstallmentReminderDue;
import com.stockflow.contracts.OrderCancelled;
import com.stockflow.contracts.OrderDelivered;
import com.stockflow.contracts.OrderPlaced;
import com.stockflow.contracts.OrderRemainderClosed;
import com.stockflow.contracts.QuoteStatusChanged;
import com.stockflow.contracts.ReturnApproved;
import com.stockflow.contracts.ReturnClosed;
import com.stockflow.contracts.ReturnReceived;
import com.stockflow.contracts.ReturnRejected;
import com.stockflow.contracts.ReturnRequested;
import com.stockflow.contracts.ReturnResolved;
import com.stockflow.contracts.SalesContractStatusChanged;
import com.stockflow.contracts.SampleRoundChanged;
import com.stockflow.contracts.SampleRoundReminderDue;
import com.stockflow.contracts.ShipmentStatusChanged;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.modulith.events.core.EventSerializer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalApplicationListenerMethodAdapter;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Sends again the customer messages whose last attempt failed in a way worth retrying, once their back-off has passed.
 *
 * <p>The same shape as {@link ProductionOrderMailRetry} (and the purchase order retry before it, 4A-8): the
 * incomplete publications of {@link OrderNotificationListener}'s, {@link ReturnNotificationListener}'s and
 * {@link EInvoiceIssuedNotificationListener}'s and {@link EInvoiceErrorNoticeNotificationListener}'s handlers are
 * read a bounded page at a time
 * ({@link PendingPublicationReader}) and
 * handed to the listener's proxy, which delivers them on its own threads and, on success, lets Spring Modulith mark
 * them complete. No second queue, no republishing to other listeners.</p>
 *
 * <p>What it adds: a publication whose message is still inside its back-off ({@code next_attempt_at}, a provider's
 * {@code Retry-After}) is passed over, not dispatched to fail again. And the position in each event type's backlog is
 * kept between runs, so a head of messages waiting out a long back-off cannot starve the ones behind it. That position
 * is only fairness - kept in memory, lost on restart, which then starts from the oldest again.</p>
 */
@Component
class CustomerEmailRetry {

    private static final Logger log = LoggerFactory.getLogger(CustomerEmailRetry.class);

    static final int PAGE = 50;

    /** A publication younger than this is still being handled by its first dispatch. */
    private static final Duration SETTLING = Duration.ofMinutes(1);

    /**
     * How long a message handed to a send is left to it before the next run may hand it over again: a full page of
     * every route queued behind the provider's 2 requests a second drains in about this long.
     */
    static final Duration LEASE = Duration.ofMinutes(5);

    private final PendingPublicationReader publications;
    private final EventSerializer serializer;
    private final CustomerEmailLog deliveries;
    private final Clock clock;
    private final List<Route<?>> routes;
    private final Map<String, UUID> positions = new ConcurrentHashMap<>();

    CustomerEmailRetry(PendingPublicationReader publications, EventSerializer serializer,
                       OrderNotificationListener orders, ReturnNotificationListener returns,
                       CustomerEmailComposer composer, EInvoiceIssuedNotificationListener einvoices,
                       EInvoiceEmailComposer einvoiceComposer, EInvoiceErrorNoticeNotificationListener errorNotices,
                       SampleRoundNotificationListener samples, SampleRoundEmailComposer sampleComposer,
                       SalesDocumentNotificationListener documents, SalesDocumentEmailComposer documentComposer,
                       CustomerEmailLog deliveries, Clock clock) {
        this.publications = publications;
        this.serializer = serializer;
        this.deliveries = deliveries;
        this.clock = clock;
        Class<?> order = OrderNotificationListener.class;
        Class<?> rma = ReturnNotificationListener.class;
        this.routes = new ArrayList<>(List.of(
                route(order, OrderPlaced.class, composer::orderPlaced, orders::on),
                route(order, ShipmentStatusChanged.class, composer::shipmentChanged, orders::on),
                route(order, OrderDelivered.class, composer::orderDelivered, orders::on),
                route(order, OrderCancelled.class, composer::orderCancelled, orders::on),
                route(order, OrderRemainderClosed.class, composer::remainderClosed, orders::on),
                route(rma, ReturnRequested.class, composer::returnRequested, returns::on),
                route(rma, ReturnApproved.class, composer::returnApproved, returns::on),
                route(rma, ReturnRejected.class, composer::returnRejected, returns::on),
                route(rma, ReturnReceived.class, composer::returnReceived, returns::on),
                route(rma, ReturnResolved.class, composer::returnResolved, returns::on),
                route(rma, ReturnClosed.class, composer::returnClosed, returns::on),
                // WF-05 E5: the issued e-invoice's mail, with its files; asking for its message reads nothing.
                route(EInvoiceIssuedNotificationListener.class, EInvoiceIssued.class, einvoiceComposer::issued,
                        einvoices::on),
                // Audit r2 M-1: the same mail sent again at staff's request, retried like the first.
                route(EInvoiceIssuedNotificationListener.class, EInvoiceMailRequested.class,
                        einvoiceComposer::resent, einvoices::on),
                // The 04/SS notice told to the buyer: no file, asking for its message reads nothing either.
                route(EInvoiceErrorNoticeNotificationListener.class, EInvoiceErrorNoticeRecorded.class,
                        einvoiceComposer::errorNoticeRecorded, errorNotices::on),
                // D137: a print sample round to look at, more photos, the reminder. The bell posts nothing twice.
                route(SampleRoundNotificationListener.class, SampleRoundChanged.class, sampleComposer::changed,
                        samples::on),
                route(SampleRoundNotificationListener.class, SampleRoundReminderDue.class, sampleComposer::reminder,
                        samples::on),
                // G1: a quote, a supplementary quote, a contract sent for the customer's answer. The bell posts nothing
                // twice; every other move of a quote or a contract calls for no message and is dispatched to complete.
                route(SalesDocumentNotificationListener.class, QuoteStatusChanged.class, documentComposer::quoteSent,
                        documents::on),
                route(SalesDocumentNotificationListener.class, SalesContractStatusChanged.class,
                        documentComposer::contractSent, documents::on)));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public void installmentReminders(InstallmentReminderNotificationListener reminders) {
        routes.add(route(InstallmentReminderNotificationListener.class,
                InstallmentReminderDue.class, reminders::message, reminders::on));
    }

    /**
     * Quote follow-up A1: the reminder before a quote's validity ends, retried like the sending it follows up. The bell
     * posts nothing twice.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public void quoteExpiryReminders(QuoteValidityNotificationListener validity,
                                     SalesDocumentEmailComposer documentComposer) {
        routes.add(route(QuoteValidityNotificationListener.class, com.stockflow.contracts.QuoteExpiringSoon.class,
                event -> Optional.of(documentComposer.quoteExpiring(event)), validity::on));
    }

    /**
     * One event type a customer-mail listener handles: how to read its publications back, which message it calls for,
     * and the listener method that sends it.
     */
    record Route<E>(Class<E> type, String listenerId, Function<E, Optional<CustomerMessage>> message,
                    Consumer<E> dispatch) {
    }

    private static <E> Route<E> route(Class<?> listener, Class<E> type,
                                      Function<E, Optional<CustomerMessage>> message, Consumer<E> dispatch) {
        try {
            var method = listener.getMethod("on", type);
            String listenerId = new TransactionalApplicationListenerMethodAdapter(null, listener, method)
                    .getListenerId();
            return new Route<>(type, listenerId, message, dispatch);
        } catch (NoSuchMethodException missing) {
            throw new IllegalStateException("Customer e-mail retry target is missing for " + type.getSimpleName(),
                    missing);
        }
    }

    @Scheduled(fixedDelayString = "${stockflow.notification.email.customer.retry-interval:PT1M}",
            initialDelayString = "${stockflow.notification.email.customer.retry-interval:PT1M}")
    @SchedulerLock(name = "notification.retryCustomerEmails", lockAtMostFor = "PT4M", lockAtLeastFor = "PT30S")
    public void retry() {
        Instant now = clock.instant();
        for (Route<?> route : routes) {
            retry(route, now);
        }
    }

    private <E> void retry(Route<E> route, Instant now) {
        String type = route.type().getName();
        UUID after = positions.get(type);
        List<PendingPublication> page = new ArrayList<>(
                publications.page(type, route.listenerId(), now.minus(SETTLING), after, PAGE));
        if (page.isEmpty() && after != null) {
            page.addAll(publications.page(type, route.listenerId(), now.minus(SETTLING), null, PAGE));
        }
        if (page.isEmpty()) {
            positions.remove(type);
            return;
        }
        positions.put(type, page.getLast().id());
        int dispatched = 0;
        for (PendingPublication publication : page) {
            try {
                E event = serializer.deserialize(publication.serializedEvent(), route.type());
                Optional<CustomerMessage> message = route.message().apply(event);
                if (message.isPresent() && deliveries.waiting(message.get().reference(), now)) {
                    continue;
                }
                // Leased first, so a send still queued behind the rate limiter at the next run is not handed over again.
                message.ifPresent(found -> deliveries.lease(found.reference(), now.plus(LEASE)));
                // Through the listener's proxy: asynchronous, and completed by Spring Modulith when it succeeds.
                route.dispatch().accept(event);
                dispatched++;
            } catch (RuntimeException failure) {
                log.warn("Customer e-mail retry could not dispatch publication {} ({})", publication.id(),
                        failure.getClass().getSimpleName());
            }
        }
        if (dispatched > 0) {
            log.info("Customer e-mail retry: {} of {} pending {} publication(s) dispatched", dispatched, page.size(),
                    route.type().getSimpleName());
        }
    }
}
