package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessCalendar;
import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.error.NotFoundException;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.customer.api.CustomerSummary;
import com.stockflow.design.api.QuoteRequests;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.QuotesFromRequests;
import com.stockflow.order.internal.domain.CostRequest;
import com.stockflow.order.internal.domain.CostSheet;
import com.stockflow.order.internal.domain.QuoteRequestProgress;
import com.stockflow.order.internal.domain.QuoteStatus;
import com.stockflow.order.internal.repository.CostSheetPersistenceMapper;
import com.stockflow.order.internal.repository.QuoteRequestProgressQueries;
import com.stockflow.order.internal.repository.QuoteRequestProgressQueries.QuoteHead;
import com.stockflow.order.internal.repository.QuoteRequestProgressQueries.ReviewHead;
import com.stockflow.order.internal.repository.SkuCostSheetJpaRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The progress of a customer's quote request (B4.1; KE-HOACH 8.1; THIET-KE k.6): the facts read here - the request
 * and its designs as they are now through {@code design :: api QuoteRequests}, the cost sheets in force and the open
 * pricing requests of its SKUs, the quote that answers it and its latest price review - and the steps decided by the
 * pure {@link QuoteRequestProgress}.
 *
 * <p>Sales read it for the customers they act for (anyone holding {@code sales-cost-sheets:READ} - the Accountant, the
 * Sales Manager - for every customer); the customer reads their own requests only, in the shorter version with no
 * internal role, name, cost, floor or margin, and the quote's id only once they have been shown the quote. A fixed
 * number of statements whatever the number of designs: one per kind of fact, the design module's read included.</p>
 */
@Service
public class QuoteRequestProgressService {

    /** The staff version: the seven steps, with the name of the Sales who hold theirs. */
    public record StaffProgress(UUID requestId, String requestStatus, UUID quoteId, String quoteNumber,
                                String quoteStatus, List<StaffStep> steps) {
    }

    /** One step; {@code holderUserName} only on a Sales step and only when the customer has a salesperson. */
    public record StaffStep(QuoteRequestProgress.Step step, String holderUserName) {
    }

    /** The customer's version: five steps, no names. */
    public record CustomerProgress(UUID requestId, String requestStatus, UUID quoteId, String quoteNumber,
                                   String quoteStatus, List<QuoteRequestProgress.CustomerStep> steps) {
    }

    private final QuoteRequests requests;
    private final QuoteRequestProgressQueries queries;
    private final SkuCostSheetJpaRepository sheets;
    private final MarginPolicyReader policy;
    private final CustomerOwnership ownership;
    private final CustomerService customers;
    private final IdentityService identity;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    QuoteRequestProgressService(QuoteRequests requests, QuoteRequestProgressQueries queries,
                                SkuCostSheetJpaRepository sheets, MarginPolicyReader policy,
                                CustomerOwnership ownership, CustomerService customers, IdentityService identity,
                                Clock clock) {
        this.requests = requests;
        this.queries = queries;
        this.sheets = sheets;
        this.policy = policy;
        this.ownership = ownership;
        this.customers = customers;
        this.identity = identity;
        this.clock = clock;
    }

    /**
     * The staff version.
     *
     * @throws BusinessException 403 {@code FORBIDDEN} for a portal customer (they read {@link #forCustomer}); 404
     *         {@code NOT_FOUND} for no such request; 409 {@code CUSTOMER_OWNED_BY_OTHER_SALES} for a customer the
     *         reader does not act for
     */
    @Transactional(readOnly = true)
    public StaffProgress forStaff(CurrentUser user, UUID requestId) {
        Objects.requireNonNull(user, "user");
        if (user.isPortalCustomer()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "A customer reads the progress of their own requests");
        }
        QuoteRequests.ProjectRequest request = requests.projectRequest(requestId)
                .orElseThrow(() -> new NotFoundException("quote-request", requestId));
        if (!user.can(OrderPermissions.COST_SHEETS, Action.READ)) {
            ownership.requireMayActFor(user, request.customerId());
        }
        Facts facts = facts(request);
        UUID sales = facts.quote() != null && facts.quote().salesOwnerId() != null ? facts.quote().salesOwnerId()
                : ownership.ownerAtDrawingUp(request.customerId());
        String salesName = sales == null ? null : identity.displayNames(Set.of(sales)).get(sales);
        List<StaffStep> steps = facts.progress().steps().stream().map(step -> new StaffStep(step,
                step.holder() == QuoteRequestProgress.HolderRole.SALES ? salesName : null)).toList();
        QuoteHead quote = facts.quote();
        return new StaffProgress(request.id(), request.status(), quote == null ? null : quote.id(),
                quote == null ? null : quote.quoteNumber(), facts.quoteStatus() == null ? null
                : facts.quoteStatus().name(), steps);
    }

    /**
     * The customer's version of one of their own requests.
     *
     * @throws BusinessException 403 {@code FORBIDDEN} for a staff reader; 404 {@code NOT_FOUND} for no such request
     *         or another customer's
     */
    @Transactional(readOnly = true)
    public CustomerProgress forCustomer(CurrentUser user, UUID requestId) {
        Objects.requireNonNull(user, "user");
        if (!user.isPortalCustomer()) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Only a portal customer reads their own progress");
        }
        UUID own = customers.findByUserId(user.userId()).map(CustomerSummary::customerId)
                .orElseThrow(() -> new NotFoundException("quote-request", requestId));
        QuoteRequests.ProjectRequest request = requests.projectRequest(requestId)
                .filter(found -> own.equals(found.customerId()))
                .orElseThrow(() -> new NotFoundException("quote-request", requestId));
        Facts facts = facts(request);
        QuoteHead quote = facts.quote();
        // A quote the customer was never shown (a first draft) is not named to them, as GET /quotes/{id} answers 404.
        boolean shown = quote != null && (facts.quoteStatus().seenByCustomer() || quote.sentAt() != null);
        return new CustomerProgress(request.id(), request.status(), shown ? quote.id() : null,
                shown ? quote.quoteNumber() : null, shown ? facts.quoteStatus().name() : null,
                facts.progress().forCustomer());
    }

    private record Facts(QuoteRequestProgress progress, QuoteHead quote, QuoteStatus quoteStatus) {
    }

    private Facts facts(QuoteRequests.ProjectRequest request) {
        Instant now = clock.instant();
        LocalDate today = BusinessCalendar.date(now);
        Set<String> skus = request.lines().stream().filter(QuoteRequests.ProjectLine::approved)
                .map(QuoteRequests.ProjectLine::customerSku).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<String, CostSheet> inForce = skus.isEmpty() ? Map.of() : sheets.findActiveWithBreaks(skus).stream()
                .map(CostSheetPersistenceMapper::toDomain)
                .collect(Collectors.toMap(CostSheet::sku, Function.identity(), (a, b) -> a));
        Map<String, QuoteRequestProgressQueries.OpenCostRequest> open = queries.openCostRequests(skus).stream()
                .collect(Collectors.toMap(QuoteRequestProgressQueries.OpenCostRequest::sku, Function.identity(),
                        (a, b) -> a));

        List<QuoteRequestProgress.Line> lines = new ArrayList<>(request.lines().size());
        Instant costingDoneAt = null;
        for (QuoteRequests.ProjectLine line : request.lines()) {
            CostSheet sheet = line.customerSku() == null ? null : inForce.get(line.customerSku());
            boolean priced = line.approved() && sheet != null
                    && CostRequest.missing(List.of(line.cartons()), Optional.of(sheet), today).isEmpty();
            if (priced && (costingDoneAt == null || sheet.enteredAt().isAfter(costingDoneAt))) {
                costingDoneAt = sheet.enteredAt();
            }
            var asked = line.customerSku() == null ? null : open.get(line.customerSku());
            lines.add(new QuoteRequestProgress.Line(line.designStatus(), line.statusSince(), priced,
                    asked == null ? null : asked.openedAt(), asked == null ? null : asked.dueAt()));
        }

        QuoteHead quote = answeringQuote(request).orElse(null);
        QuoteStatus status = quote == null ? null : statusAt(quote, now);
        QuoteRequestProgress.QuoteFacts quoteFacts = quote == null ? null : quoteFacts(quote, status);
        return new Facts(QuoteRequestProgress.of(lines, "OPEN".equals(request.status()), costingDoneAt, quoteFacts,
                now), quote, status);
    }

    /** The quote a merge ask was absorbed into, else the one drawn from the request. */
    private Optional<QuoteHead> answeringQuote(QuoteRequests.ProjectRequest request) {
        if (request.merge() != null && "ABSORBED".equals(request.merge().state())
                && request.merge().mergedIntoQuoteId() != null) {
            return queries.quote(request.merge().mergedIntoQuoteId());
        }
        return queries.quoteOfRequest(QuotesFromRequests.requestKeyOf(QuotesFromRequests.Scope.PROJECT,
                request.id()));
    }

    private QuoteRequestProgress.QuoteFacts quoteFacts(QuoteHead quote, QuoteStatus status) {
        boolean pending = status == QuoteStatus.DRAFT && "PENDING".equals(quote.priceReview());
        ReviewHead review = status == QuoteStatus.CANCELLED ? null : queries.latestReview(quote.id()).orElse(null);
        Instant submitted = pending && review != null && "PENDING".equals(review.outcome())
                ? review.submittedAt() : null;
        Instant due = submitted == null ? null
                : BusinessHours.standard().plusWorkingHours(submitted, policy.company().priceReviewDueHours());
        boolean approved = review != null && "APPROVED".equals(review.outcome())
                && review.revision() == quote.revision();
        // A draft again: since it last became one - reopened after the customer's answer, taken back by Sales, merged
        // (its history, SOAT-CODE-3 #6) - or since its price review of this revision was refused or withdrawn,
        // whichever came last.
        Instant backToDraft = null;
        if (status == QuoteStatus.DRAFT && !pending) {
            Instant handedBack = review != null && review.revision() == quote.revision()
                    && ("REJECTED".equals(review.outcome()) || "WITHDRAWN".equals(review.outcome()))
                    ? review.decidedAt() : null;
            backToDraft = latest(handedBack, queries.lastBackToDraft(quote.id()).orElse(null));
        }
        return new QuoteRequestProgress.QuoteFacts(status, pending, submitted, due, approved, quote.sentAt(),
                quote.respondedAt(), backToDraft);
    }

    private static Instant latest(Instant a, Instant b) {
        if (a == null) {
            return b;
        }
        return b == null || a.isAfter(b) ? a : b;
    }

    /** As {@code Quote.statusAt}: a sent quote past its validity is EXPIRED. */
    private static QuoteStatus statusAt(QuoteHead quote, Instant now) {
        QuoteStatus status = QuoteStatus.valueOf(quote.status());
        return status == QuoteStatus.SENT && quote.validUntil() != null && !now.isBefore(quote.validUntil())
                ? QuoteStatus.EXPIRED : status;
    }
}
