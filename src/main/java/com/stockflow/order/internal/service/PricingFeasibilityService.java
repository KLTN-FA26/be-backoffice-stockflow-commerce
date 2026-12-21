package com.stockflow.order.internal.service;

import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.contracts.PricingRequestCosted;
import com.stockflow.contracts.PricingRequestFeasibilityConfirmed;
import com.stockflow.order.internal.domain.PricingRequest;
import com.stockflow.order.internal.domain.PricingRequestRepository;
import com.stockflow.order.internal.repository.PricingRequestQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The Production Coordinator's step before costing (owner decision 20/12, replacing the route lock of 18/12): they
 * confirm the delivery schedule can be met, with an optional note, or return the request to Sales
 * ({@link PricingRequestService#returnToSales}). Nothing is chosen, marked or locked: which plant is free is a fact of
 * the moment only the coordinator knows, and the base price must not depend on it. The warehouse and each production
 * order's producer are chosen once the order is confirmed ({@code ShippingWarehouseService},
 * {@code ProductionOrderService}).
 *
 * <p>Confirming is refused while a line's print method is printed by no ACTIVE producer
 * ({@code PRICING_REQUEST_NO_PRODUCER}; {@link PrintingProducers}): the coordinator then returns it to Sales. At the end,
 * in the same transaction, the costs of an identical earlier request are reused (D13, {@link PricingCostReuse}). Lock
 * order: the request's row, then the sheets it writes.</p>
 */
@Service
public class PricingFeasibilityService {

    private static final Logger log = LoggerFactory.getLogger(PricingFeasibilityService.class);

    /** The coordinator's confirmation (HOP-DONG-API §3). */
    public record Confirm(long version, String note) {
    }

    private final PricingRequestRepository requests;
    private final PricingRequestService requestService;
    private final PricingRequestQueries queries;
    private final PricingCostReuse reuse;
    private final PrintingProducers printing;
    private final MarginPolicyReader policies;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    PricingFeasibilityService(PricingRequestRepository requests, PricingRequestService requestService,
                              PricingRequestQueries queries, PricingCostReuse reuse, PrintingProducers printing,
                              MarginPolicyReader policies, ApplicationEventPublisher events, Clock clock) {
        this.requests = requests;
        this.requestService = requestService;
        this.queries = queries;
        this.reuse = reuse;
        this.printing = printing;
        this.policies = policies;
        this.events = events;
        this.clock = clock;
    }

    /**
     * Confirms AWAITING_ROUTE feasible: AWAITING_COST, or COSTED at once when the costs of an identical earlier request
     * are in force and reused.
     *
     * @throws com.stockflow.common.error.BusinessException {@code PRICING_REQUEST_NOT_FOUND}, {@code OPTIMISTIC_LOCK},
     *         {@code PRICING_REQUEST_STATE_INVALID}, {@code PRICING_REQUEST_NO_PRODUCER}, {@code VALIDATION_FAILED}
     */
    @Transactional
    public PricingRequestViews.Detail confirm(CurrentUser user, UUID id, Confirm command) {
        PricingRequest request = requests.findForUpdate(id).orElseThrow(PricingRequestService::notFound);
        PricingRequestService.requireVersion(request, command.version());
        Instant now = clock.instant();
        request.confirmFeasibility(command.note(), printing.of(request).unprintable(), user.userId(),
                BusinessHours.standard(), policies.company().costRequestDueHours(), now);
        PricingRequest saved = requests.save(request);
        Optional<PricingRequest> reusedFrom = reuse.reuse(saved, now);
        events.publishEvent(new PricingRequestFeasibilityConfirmed(saved.id(), saved.requestNumber(),
                saved.customerId(), saved.costDueAt(), reusedFrom.isPresent(), now));
        if (reusedFrom.isPresent()) {
            events.publishEvent(new PricingRequestCosted(saved.id(), saved.requestNumber(), saved.customerId(),
                    saved.confirmedBy(), reusedFrom.get().id(), queries.costValidUntil(List.of(saved.id()))
                    .get(saved.id()), List.of(), now));
            log.info("Pricing request {} confirmed feasible and costed by reuse of {}", saved.requestNumber(),
                    reusedFrom.get().requestNumber());
        } else {
            log.info("Pricing request {} confirmed feasible", saved.requestNumber());
        }
        return requestService.get(user, id);
    }
}
