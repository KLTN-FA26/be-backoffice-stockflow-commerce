package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.contracts.QuoteDrawnFromRequest;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.order.api.QuoteCards;
import com.stockflow.order.api.QuotesFromRequests;
import com.stockflow.order.internal.domain.Quote;
import com.stockflow.order.internal.domain.QuoteRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * {@link QuotesFromRequests}: the one place a project's quote request becomes a DRAFT quote (kltn-docs 14 BR-22, 16
 * BR-11) - a quote is asked over a project, never on a single design (owner, 2026-12-01) - for the chat's card and
 * the back office's request inbox alike. It lives here, not in the chat, because the quote is this
 * module's and the request is read through {@code design :: api}, which this module already depends on; the chat calls
 * it and then does what only the chat can (its card, its conversation), the inbox's controller answers with the quote.
 *
 * <p><b>Once per request.</b> The quote's request id is derived from the quote request's id, and the quote request's
 * advisory lock ({@link QuoteRepository#lockRequest}) is taken before anything is read, so two presses - from the card
 * and from the inbox, or two salespeople - queue: the second finds the first's quote and answers it, even though the
 * request is CLOSED by then. A request closed without a quote (Sales settled it otherwise) is refused.</p>
 *
 * <p>The lines are the request's own: one per design, the design's customer SKU at the cartons asked - a suggestion
 * Sales change on the draft. The delivery date asked is kept unless it has passed. The quote is valid
 * {@code stockflow.order.quote.draft-from-request-validity} until Sales change it.</p>
 */
@Service
@Transactional
public class QuoteFromRequestService implements QuotesFromRequests {

    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");

    private final QuoteRequests requests;
    private final QuoteCards quotes;
    private final QuoteRepository repository;
    private final ApplicationEventPublisher events;
    private final Clock clock;
    private final Duration validity;
    private final CustomerOwnership ownership;

    public QuoteFromRequestService(QuoteRequests requests, QuoteCards quotes, QuoteRepository repository,
                                   ApplicationEventPublisher events, Clock clock,
                                   @Value("${stockflow.order.quote.draft-from-request-validity:P14D}") Duration validity,
                                   CustomerOwnership ownership) {
        if (validity == null || validity.isNegative() || validity.isZero()) {
            throw new IllegalArgumentException("stockflow.order.quote.draft-from-request-validity must be positive");
        }
        this.requests = requests;
        this.quotes = quotes;
        this.repository = repository;
        this.events = events;
        this.clock = clock;
        this.validity = validity;
        this.ownership = ownership;
    }

    @Override
    public Drawn draw(CurrentUser staff, Scope scope, UUID requestId) {
        // AUTH-2: the chat card calls this too, behind the chat's own permission; drawing up a quote is creating one.
        staff.require(OrderPermissions.QUOTES, com.stockflow.common.security.Action.CREATE);
        UUID quoteRequestId = quoteRequestId(scope, requestId);
        repository.lockRequest(quoteRequestId);
        Optional<Quote> earlier = repository.findByRequestId(quoteRequestId);
        if (earlier.isPresent()) {
            Quote drawn = earlier.get();
            requireReachable(staff, drawn.customerId());
            if (drawn.status() == com.stockflow.order.internal.domain.QuoteStatus.CANCELLED && drawn.sentAt() == null) {
                // LC-3: the request closed when its draft was drawn; cancelling the draft is Sales closing it.
                throw new BusinessException(ErrorCode.DESIGN_QUOTE_REQUEST_CLOSED,
                        "The quote drawn from this request was cancelled before it was sent")
                        .localized("refusal.quote.requestWithdrawn", drawn.quoteNumber());
            }
            return new Drawn(earlier.get().id(), earlier.get().quoteNumber(), earlier.get().customerId(), false);
        }
        // 14 BR-25: drawing the quote up is for whoever may act for the customer - refused before the request is
        // closed, and before anything about it is told (project). It claims nobody (D43).
        Asked asked = project(staff, requestId);
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, BUSINESS_ZONE);
        // Flow audit 2026-12-03 §2.2: the quote is the request's project's, delivered where the request asked (Q15).
        // Plan 2 of 2026-12-04, section C: the dates suggested for several deliveries, those not past by now.
        List<LocalDate> suggested = asked.wantedDates().stream().filter(day -> !day.isBefore(today)).toList();
        QuoteCards.Card quote = quotes.draft(staff, new QuoteCards.Draft(quoteRequestId, asked.customerId(),
                asked.projectId(), asked.lines(),
                firstDate(asked.wanted(), suggested, today), now.plus(validity),
                asked.deliveryAddressId(), suggested));
        // Answered by this quote - one quote of every design on the request (14 BR-22) - the request closes, so it no
        // longer reads as waiting in the request lists, and the next order asks again. Closing publishes the request's
        // own event, which the chat's card and the notifications follow.
        requests.closeProject(requestId, staff.userId());
        events.publishEvent(new QuoteDrawnFromRequest(quote.id(), quote.number(), asked.customerId(), scope.name(),
                requestId, staff.userId(), now));
        return new Drawn(quote.id(), quote.number(), asked.customerId(), true);
    }

    /**
     * Owner decision 2026-12-14: a request of a customer the staff member may not act for is not in their Sales box,
     * so drawing a quote from it is answered as if it did not exist - 404, not the owner-naming 409 of a quote step.
     */
    private void requireReachable(CurrentUser staff, UUID customerId) {
        if (!ownership.mayActFor(staff, customerId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
    }

    /**
     * The quote's requested delivery date: the one the customer asked, while it is not past; else, of several suggested,
     * the first not past by now - so the date and the planned batches agree.
     */
    private static LocalDate firstDate(LocalDate wanted, List<LocalDate> suggested, LocalDate today) {
        if (wanted != null && !wanted.isBefore(today)) {
            return wanted;
        }
        return suggested.isEmpty() ? null : suggested.getFirst();
    }

    /** The quote's request id for a quote request: {@link QuotesFromRequests#requestKeyOf}. */
    static UUID quoteRequestId(Scope scope, UUID requestId) {
        return QuotesFromRequests.requestKeyOf(scope, requestId);
    }

    private record Asked(UUID customerId, UUID projectId, UUID deliveryAddressId, List<QuoteCards.DraftLine> lines,
                         LocalDate wanted, List<LocalDate> wantedDates) {
    }

    /**
     * A project's request, read under its lock (taken after its project's, as the customer's changes take them): a
     * line asked before its design was approved (12 BR-25) is drawn only once it is, and no line moves meanwhile.
     */
    private Asked project(CurrentUser staff, UUID requestId) {
        QuoteRequests.ProjectRequest asked = requests.lockProjectRequest(requestId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        requireReachable(staff, asked.customerId());
        requireOpen(asked.status());
        if (asked.mergePending()) {
            // Flow audit 2026-12-03 §4.4: a merge ask is answered by merging or declining it, not by a quote of its own.
            throw new BusinessException(ErrorCode.DESIGN_QUOTE_REQUEST_CLOSED, "The request asks to merge into a quote; "
                    + "merge or decline it", List.of(), Map.of("reason", "MERGE_PENDING"),
                    "refusal.quote.requestIsMergeAsk");
        }
        List<String> waiting = asked.lines().stream()
                .filter(l -> !"APPROVED".equals(l.designStatus()) || l.customerSku() == null)
                .map(l -> l.designId().toString()).toList();
        if (!waiting.isEmpty()) {
            throw new BusinessException(ErrorCode.DESIGN_NOT_APPROVED, waiting.size() + " design(s) of the request "
                    + "are not approved yet; the quote follows their approval", List.of(),
                    Map.of("designIds", waiting), "refusal.quote.requestDesignNotApproved");
        }
        // The address the customer asked for (flow audit 2026-12-03 §3): the quote starts with it; null when none.
        return new Asked(asked.customerId(), asked.projectId(), asked.deliveryAddressId(), asked.lines().stream()
                .map(l -> new QuoteCards.DraftLine(l.customerSku(), l.cartons())).toList(), asked.desiredDeliveryDate(),
                asked.desiredDeliveryDates());
    }

    private static void requireOpen(String status) {
        if (!"OPEN".equals(status)) {
            throw new BusinessException(ErrorCode.DESIGN_QUOTE_REQUEST_CLOSED);
        }
    }
}
