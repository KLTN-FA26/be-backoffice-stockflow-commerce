package com.stockflow.design.internal.service;

import com.stockflow.common.api.FieldError;
import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.DesignProjectQuoteRequestClosed;
import com.stockflow.contracts.DesignProjectQuoteRequested;
import com.stockflow.contracts.QuoteMergeAskDecided;
import com.stockflow.design.internal.domain.DesiredDelivery;
import com.stockflow.design.internal.domain.DesignDecisionType;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.MergeAsk;
import com.stockflow.design.internal.domain.ProjectEventType;
import com.stockflow.design.internal.domain.QuoteRequestRules;
import com.stockflow.design.internal.domain.WhenAsked;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectQuoteRequestJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectQuoteRequestLineJpaEntity;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import com.stockflow.design.internal.repository.DesignProjectQuoteRequestJpaRepository;
import com.stockflow.design.internal.repository.DesignProjectQuoteRequestLineJpaRepository;
import com.stockflow.design.spi.ProjectDeals;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.MessageSource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A customer's ask to merge designs into a live quote of the same project and address, and what becomes of it (flow
 * audit 2026-12-03 §4, decisions Q1, Q2, Q11, Q12). The request is an ordinary project quote request naming the quote
 * ({@code merge_quote_id}); its state is {@link MergeAsk}'s.
 *
 * <p><b>Lock order.</b> L1, the customer asks: design_project → design_draft (by id) → the merge ask waiting on the
 * quote → the quote FOR UPDATE ({@link ProjectDeals#askMerge}). L2, Sales decide: design_project → the request (then
 * the quote, which the order module takes). No path locks a quote and then a project: what a quote's own move means
 * for a waiting ask is decided after commit ({@link MergeAskFollowsQuote}), under these locks.</p>
 *
 * <p>All the merge asks on one quote fold into one waiting ask ({@code uk_design_project_quote_request_merge_pending}),
 * so Sales absorb once. A design asked again on it, or already on the quote, needs the customer's choice - replace the
 * cartons or add to them - as an ordinary request does (§3.2): nothing is overwritten silently.</p>
 */
@Service
@Transactional
public class QuoteRequestMergeService {

    private static final Locale VIETNAMESE = Locale.forLanguageTag("vi");

    private final DesignProjectQuoteRequestService requestService;
    private final DesignProjectService projectService;
    private final DesignProjectQuoteRequestJpaRepository requests;
    private final DesignProjectQuoteRequestLineJpaRepository lines;
    private final DesignDecisionJpaRepository decisions;
    private final ObjectProvider<ProjectDeals> deals;
    private final ApplicationEventPublisher events;
    private final MessageSource messages;
    private final Clock clock;

    public QuoteRequestMergeService(DesignProjectQuoteRequestService requestService,
                                    DesignProjectService projectService,
                                    DesignProjectQuoteRequestJpaRepository requests,
                                    DesignProjectQuoteRequestLineJpaRepository lines,
                                    DesignDecisionJpaRepository decisions, ObjectProvider<ProjectDeals> deals,
                                    ApplicationEventPublisher events, MessageSource messages, Clock clock) {
        this.requestService = requestService;
        this.projectService = projectService;
        this.requests = requests;
        this.lines = lines;
        this.decisions = decisions;
        this.deals = deals;
        this.events = events;
        this.messages = messages;
        this.clock = clock;
    }

    /** Where the customer asks the lines to go: the quote they chose, at the version they read it. */
    public record Destination(UUID quoteId, long quoteVersion) {
    }

    /**
     * §4.3: the customer asks to merge {@code asked} into the quote of {@code destination}. Approved designs only - a
     * quote needs their SKUs. Folded into the ask already waiting on that quote, if any. A quote sent is asked to change
     * for the customer by the order module; the ask then waits for Sales. Asking the same again changes nothing.
     *
     * @throws BusinessException 409 {@code DESIGN_NOT_APPROVED} with {@code details.designIds}; 409
     *         {@code QUOTE_REQUEST_DESIGN_ALREADY_ASKED} with {@code details.conflicts} for a design on the quote or on
     *         the waiting ask without a REPLACE / ADD choice; 409 {@code QUOTE_MERGE_TARGET_CHANGED} /
     *         {@code QUOTE_MERGE_TARGET_INVALID} from the order module; the request's own refusals (address, dates,
     *         cartons, an inactive customer, a design not of the project)
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public DesignProjectQuoteRequestService.Asked askMerge(UUID projectId, UUID actor,
                                                           List<DesignProjectQuoteRequestService.LineInput> asked,
                                                           LocalDate desiredDeliveryDate, UUID deliveryAddressId,
                                                           Destination chosen, UUID conversationId) {
        return askMerge(projectId, actor, asked, desiredDeliveryDate, null, deliveryAddressId, chosen, conversationId);
    }

    /**
     * {@link #askMerge(UUID, UUID, List, LocalDate, UUID, Destination, UUID)} with the delivery dates the customer
     * suggests (plan 2 of 2026-12-04, section C): given, they replace what a waiting ask suggested, as a date does.
     */
    @Auditable(action = AuditAction.CREATE, resourceType = "design-project", resourceId = "#projectId")
    public DesignProjectQuoteRequestService.Asked askMerge(UUID projectId, UUID actor,
                                                           List<DesignProjectQuoteRequestService.LineInput> asked,
                                                           LocalDate desiredDeliveryDate,
                                                           List<LocalDate> desiredDeliveryDates,
                                                           UUID deliveryAddressId, Destination chosen,
                                                           UUID conversationId) {
        Objects.requireNonNull(chosen, "destination");
        // The quote-options name a SUPPLEMENT deal by its supplementary quote; the ask locks and versions the base.
        ProjectDeals dealSource = deals.getIfAvailable();
        Destination destination = dealSource == null || chosen.quoteId() == null ? chosen
                : new Destination(dealSource.dealQuoteOf(chosen.quoteId()), chosen.quoteVersion());
        List<DesignProjectQuoteRequestService.LineInput> wanted = asked == null ? List.of() : asked;
        if (wanted.isEmpty()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Add at least one design to the quote request")
                    .localized("refusal.design.projectNoLine");
        }
        Set<UUID> named = requestService.requireValidAsk(wanted, desiredDeliveryDate);
        DesiredDelivery desired = requestService.wish(desiredDeliveryDate, desiredDeliveryDates, "");
        DesignProjectJpaEntity project = projectService.lock(projectId, actor);
        requestService.requireActiveCustomer(actor, project);
        DesignProjectQuoteRequestService.DeliveryAddress address = requestService.addressOf(project.getCustomerId(),
                deliveryAddressId, "deliveryAddressId");
        Optional<DesignProjectQuoteRequestJpaEntity> waiting = requests.findPendingMerge(destination.quoteId())
                .filter(found -> found.getProjectId().equals(projectId));
        List<UUID> kept = waiting.map(found -> lines.findByRequestIdIn(List.of(found.getId())).stream()
                .map(DesignProjectQuoteRequestLineJpaEntity::getDraftId).toList()).orElse(List.of());
        Map<UUID, DesignDraftJpaEntity> designs = requestService.lockDesigns(projectId, named, kept);
        requireApproved(named, designs);
        Optional<DesignProjectQuoteRequestJpaEntity> pending = waiting.flatMap(found ->
                requestService.lockFresh(found.getId())).filter(r -> r.mergeState() == MergeAsk.State.PENDING);
        if (pending.isPresent() && !pending.get().getAddressKey().equals(address.key())) {
            // One waiting ask per quote, one address per ask: a second address goes to its own quote.
            throw new BusinessException(ErrorCode.QUOTE_MERGE_TARGET_INVALID, "A merge ask of another address waits on "
                    + "this quote", List.of(), Map.of("reason", "OTHER_ADDRESS"), "refusal.quote.mergeTargetInvalid",
                    "");
        }
        List<DesignProjectQuoteRequestLineJpaEntity> before = pending
                .map(r -> lines.findByRequestIdIn(List.of(r.getId()))).orElse(List.of());
        Map<UUID, String> skus = requestService.customerSkusOf(designs.values());
        Optional<ProjectDeals.Deal> deal = liveDeal(projectId, destination.quoteId());
        Map<String, Integer> onQuote = new LinkedHashMap<>();
        deal.ifPresent(d -> d.lines().forEach(l -> onQuote.merge(l.sku(), l.cartons(), Integer::sum)));
        Map<UUID, Line> planned = new LinkedHashMap<>();
        before.stream().sorted(Comparator.comparing(DesignProjectQuoteRequestLineJpaEntity::getDraftId))
                .forEach(l -> planned.put(l.getDraftId(), new Line(l.getCartons(), l.getOnExisting())));
        List<DesignProjectQuoteRequestService.Conflict> conflicts = new ArrayList<>();
        for (int i = 0; i < wanted.size(); i++) {
            DesignProjectQuoteRequestService.LineInput line = wanted.get(i);
            String sku = skus.get(line.designId());
            Integer quoted = sku == null ? null : onQuote.get(sku);
            Line earlier = planned.get(line.designId());
            MergeAsk.OnExisting choice = choiceOf(line.whenAlreadyAsked());
            if ((quoted != null || earlier != null) && choice == null) {
                int now = earlier != null ? earlier.cartons() : quoted;
                List<WhenAsked> choices = QuoteRequestRules.choicesAgain(now, line.cartons());
                String name = designs.get(line.designId()).getName();
                conflicts.add(earlier != null || deal.isEmpty()
                        ? new DesignProjectQuoteRequestService.Conflict(i, line.designId(), name, "REQUEST",
                                pending.map(DesignProjectQuoteRequestJpaEntity::getId).orElse(null),
                                destination.quoteId(), null, now, line.cartons(), choices, null)
                        : DesignProjectQuoteRequestService.Conflict.onDeal(i, line.designId(), name, deal.get(), now,
                                line.cartons(), choices, null));
                continue;
            }
            int cartons = earlier == null ? line.cartons()
                    : MergeAsk.cartonsAskedAgain(earlier.cartons(), line.cartons(), choice);
            if (cartons > QuoteRequestRules.MAX_CARTONS) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED, "At most " + QuoteRequestRules.MAX_CARTONS
                        + " cartons of a design", List.of(FieldError.localized("lines[" + i + "].cartons",
                        "at most " + QuoteRequestRules.MAX_CARTONS, "Max", "refusal.design.cartonsRange",
                        QuoteRequestRules.MAX_CARTONS)), Map.of(), "refusal.design.cartonsRange",
                        QuoteRequestRules.MAX_CARTONS);
            }
            MergeAsk.OnExisting onExisting = quoted == null ? null
                    : earlier != null && earlier.onExisting() != null ? earlier.onExisting() : choice;
            planned.put(line.designId(), new Line(cartons, onExisting));
        }
        if (!conflicts.isEmpty()) {
            throw new BusinessException(ErrorCode.QUOTE_REQUEST_DESIGN_ALREADY_ASKED, conflicts.size()
                    + " design(s) are already on the quote or on the merge ask: choose to replace or add the cartons",
                    conflicts.stream().map(c -> FieldError.localized("lines[" + c.index() + "].whenAlreadyAsked",
                            "This design is already on the quote or the merge ask; choose REPLACE or ADD",
                            "AlreadyAsked", "refusal.quoteRequest.designAlreadyAsked", c.designName())).toList(),
                    Map.of("conflicts", conflicts.stream().map(DesignProjectQuoteRequestService.Conflict::details)
                            .toList()), "refusal.quoteRequest.designAlreadyAsked", conflicts.stream()
                            .map(DesignProjectQuoteRequestService.Conflict::designName).distinct()
                            .collect(Collectors.joining(", ")));
        }
        DesiredDelivery wish = desired.given() || pending.isEmpty() ? desired : pending.get().desiredDelivery();
        if (pending.isPresent() && same(before, planned, pending.get().desiredDelivery(), wish)) {
            return new DesignProjectQuoteRequestService.Asked(requestService.views(List.of(pending.get())).getFirst(),
                    false);
        }
        ProjectDeals source = Objects.requireNonNull(deals.getIfAvailable(), "ProjectDeals");
        ProjectDeals.MergeTarget target = source.askMerge(new ProjectDeals.MergeAsk(actor, project.getCustomerId(),
                projectId, destination.quoteId(), destination.quoteVersion(), address.key(),
                feedback(wanted, designs)));
        DesignProjectQuoteRequestJpaEntity request;
        if (pending.isPresent()) {
            request = pending.get();
            // Deleted and flushed before the new lines go in: Hibernate would otherwise insert first and meet the key.
            lines.deleteAll(before);
            lines.flush();
            request.askAgain(wish);
            request = requests.saveAndFlush(request);
        } else {
            request = requests.saveAndFlush(DesignProjectQuoteRequestJpaEntity.mergeAsk(projectId, actor, wish,
                    address.id(), destination.quoteId()));
        }
        Set<UUID> askedNow = wanted.stream().map(DesignProjectQuoteRequestService.LineInput::designId)
                .collect(Collectors.toSet());
        List<DesignProjectQuoteRequested.Line> facts = new ArrayList<>();
        UUID requestId = request.getId();
        planned.forEach((designId, line) -> {
            lines.save(new DesignProjectQuoteRequestLineJpaEntity(requestId, designId, line.cartons(),
                    line.onExisting()));
            if (askedNow.contains(designId)) {
                decisions.save(new DesignDecisionJpaEntity(designs.get(designId), actor,
                        DesignDecisionType.QUOTE_REQUESTED.name(), line.cartons() + " carton(s), merge into quote "
                        + destination.quoteId() + ", project request " + requestId));
            }
            facts.add(new DesignProjectQuoteRequested.Line(designId, skus.get(designId), line.cartons()));
        });
        lines.flush();
        projectService.record(project, actor, ProjectEventType.PROJECT_QUOTE_REQUESTED, "Request " + requestId
                + " asks to merge into quote " + destination.quoteId() + ": " + wanted.stream()
                .map(l -> l.designId() + " x" + l.cartons()).collect(Collectors.joining(", ")));
        events.publishEvent(new DesignProjectQuoteRequested(requestId, projectId, project.getCustomerId(), facts,
                wish.date(), clock.instant(), address.id(), destination.quoteId(), target.quoteId(), conversationId,
                target.baseQuoteNumber(), wish.dates()));
        return new DesignProjectQuoteRequestService.Asked(requestService.views(List.of(request)).getFirst(),
                pending.isEmpty());
    }

    /**
     * §4.5: the customer takes a waiting merge ask back - closed ({@code CLOSE}), or kept as the ordinary request of its
     * address ({@code SEPARATE}) when that address has none open. A quote the system asked to change stays so: the
     * customer cannot take back a change request; Sales reopen it and send it again.
     *
     * @throws BusinessException 409 {@code QUOTE_MERGE_ASK_NOT_PENDING} once decided; 409
     *         {@code QUOTE_REQUEST_DESIGN_ALREADY_ASKED} ({@code details.reason = SAME_ADDRESS_HAS_ONE_REQUEST}) for
     *         SEPARATE when the address has a request open; 404 for anyone but the project's owner
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design-project-quote-request", resourceId = "#requestId")
    public DesignProjectQuoteRequestService.ProjectQuoteRequestView withdraw(UUID requestId, UUID actor,
                                                                             MergeAsk.Withdrawal mode) {
        Objects.requireNonNull(mode, "mode");
        DesignProjectQuoteRequestService.LockedRequest locked = requestService.lockProjectRequest(requestId);
        projectService.own(locked.project().getId(), actor);
        DesignProjectQuoteRequestJpaEntity request = locked.request();
        requirePending(request);
        boolean reopen = mode == MergeAsk.Withdrawal.SEPARATE;
        if (reopen && requests.findOpen(request.getProjectId(), request.getAddressKey()).isPresent()) {
            throw new BusinessException(ErrorCode.QUOTE_REQUEST_DESIGN_ALREADY_ASKED, "The address has a quote request "
                    + "open already", List.of(), Map.of("reason", "SAME_ADDRESS_HAS_ONE_REQUEST"),
                    "refusal.quote.mergeSeparateTaken");
        }
        Instant now = clock.instant();
        request.withdrawMerge(reopen, now, actor);
        request = requests.saveAndFlush(request);
        decided(locked.project(), request, MergeAsk.Outcome.WITHDRAWN, null, actor, reopen, now);
        return requestService.views(List.of(request)).getFirst();
    }

    /**
     * §4.4 step 8: Sales merged the ask's lines into {@code intoQuoteId}, in the order module's transaction, after
     * {@link #lockForDecision}. Merging into the same quote again changes nothing.
     *
     * @throws BusinessException 409 {@code QUOTE_MERGE_ASK_NOT_PENDING} once decided otherwise
     */
    public void closeMerged(UUID requestId, UUID intoQuoteId, UUID salesUserId) {
        DesignProjectQuoteRequestService.LockedRequest locked = requestService.lockProjectRequest(requestId);
        DesignProjectQuoteRequestJpaEntity request = locked.request();
        if (request.mergeState() == MergeAsk.State.ABSORBED && intoQuoteId.equals(request.getMergedIntoQuoteId())) {
            return;
        }
        requirePending(request);
        Instant now = clock.instant();
        request.absorbInto(intoQuoteId, now, salesUserId);
        request = requests.saveAndFlush(request);
        events.publishEvent(new DesignProjectQuoteRequestClosed(request.getId(), request.getProjectId(),
                locked.project().getCustomerId(), salesUserId, now));
        decided(locked.project(), request, MergeAsk.Outcome.ABSORBED, null, salesUserId, false, now);
    }

    /**
     * §4.4 decline, and §4.6 for the system ({@code salesUserId} null): the ask becomes the ordinary request of its
     * address, or closes when that address has one open already (Q12) - the card then offers to ask again, which meets
     * the §3.2 choice rather than overwriting the open request.
     *
     * @throws BusinessException 400 for a blank reason or one over {@value MergeAsk#MAX_DECLINE_REASON} characters;
     *         409 {@code QUOTE_MERGE_ASK_NOT_PENDING} once decided
     */
    public DesignProjectQuoteRequestService.ProjectQuoteRequestView decline(UUID requestId, String reason,
                                                                            UUID salesUserId) {
        String why = reason == null ? "" : reason.strip();
        if (why.isEmpty() || why.length() > MergeAsk.MAX_DECLINE_REASON) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Say why the merge is declined",
                    List.of(FieldError.localized("reason", "reason must be 1 to " + MergeAsk.MAX_DECLINE_REASON
                            + " characters", "Size", "refusal.design.closeReasonRequired",
                            MergeAsk.MAX_DECLINE_REASON)), Map.of(), "refusal.design.closeReasonRequired",
                    MergeAsk.MAX_DECLINE_REASON);
        }
        DesignProjectQuoteRequestService.LockedRequest locked = requestService.lockProjectRequest(requestId);
        DesignProjectQuoteRequestJpaEntity request = locked.request();
        requirePending(request);
        boolean reopen = requests.findOpen(request.getProjectId(), request.getAddressKey()).isEmpty();
        Instant now = clock.instant();
        request.declineMerge(why, reopen, now, salesUserId);
        request = requests.saveAndFlush(request);
        if (!reopen) {
            events.publishEvent(new DesignProjectQuoteRequestClosed(request.getId(), request.getProjectId(),
                    locked.project().getCustomerId(), salesUserId, now));
        }
        decided(locked.project(), request, MergeAsk.Outcome.DECLINED, why, salesUserId, reopen, now);
        return requestService.views(List.of(request)).getFirst();
    }

    /**
     * §4.6: the quote {@code quoteId} was cancelled or expired while a merge ask waited on it; the system declines it,
     * saying why. After commit, under the design module's locks; nothing waiting changes nothing. {@code by}: who
     * cancelled the quote, null when it expired by itself.
     */
    public void quoteEnded(UUID quoteId, String quoteNumber, String status, UUID by) {
        requests.findPendingMerge(quoteId).ifPresent(found -> {
            String key = "CANCELLED".equals(status) ? "merge.declined.quoteCancelled" : "merge.declined.quoteExpired";
            String reason = messages.getMessage(key, new Object[] {quoteNumber}, VIETNAMESE);
            DesignProjectQuoteRequestService.LockedRequest locked = requestService.lockProjectRequest(found.getId());
            if (locked.request().mergeState() == MergeAsk.State.PENDING) {
                decline(found.getId(), reason, by);
            }
        });
    }

    /**
     * The merge ask, locked after its project (L2), as the order module reads it to absorb or decline it; empty for
     * none.
     */
    public Optional<MergeAskRead> lockForDecision(UUID requestId) {
        if (requests.findById(requestId).isEmpty()) {
            return Optional.empty();
        }
        DesignProjectQuoteRequestService.LockedRequest locked = requestService.lockProjectRequest(requestId);
        return Optional.of(read(locked.request(), locked.project().getCustomerId()));
    }

    /** The merge asks waiting on any of {@code quoteIds}, read. */
    @Transactional(readOnly = true)
    public List<MergeAskRead> pendingOn(List<UUID> quoteIds) {
        if (quoteIds.isEmpty()) {
            return List.of();
        }
        List<DesignProjectQuoteRequestJpaEntity> found = requests.findPendingMerges(quoteIds);
        return found.stream().map(r -> read(r, null)).toList();
    }

    /**
     * A merge ask as the order module reads it: the view, the state, the address key and each line's choice.
     *
     * @param customerId the project's customer; null when not read under the lock
     */
    public record MergeAskRead(DesignProjectQuoteRequestService.ProjectQuoteRequestView view, MergeAsk.State state,
                               UUID addressKey, UUID customerId) {
    }

    private MergeAskRead read(DesignProjectQuoteRequestJpaEntity request, UUID customerId) {
        DesignProjectQuoteRequestService.ProjectQuoteRequestView view = requestService.views(List.of(request))
                .getFirst();
        return new MergeAskRead(view, request.mergeState(), request.getAddressKey(),
                customerId != null ? customerId : view.customerId());
    }

    private void decided(DesignProjectJpaEntity project, DesignProjectQuoteRequestJpaEntity request,
                         MergeAsk.Outcome outcome, String reason, UUID by, boolean reopened, Instant at) {
        if (by != null) {
            // The project's history names who acted (actor_id NOT NULL); a quote that expired by itself declines the
            // ask with no one to name, and the request's own merge columns keep that decision.
            projectService.record(project, by, ProjectEventType.PROJECT_QUOTE_REQUESTED, "Merge ask " + request.getId()
                    + " " + outcome + (reason == null ? "" : ": " + reason));
        }
        events.publishEvent(new QuoteMergeAskDecided(request.getId(), request.getProjectId(), project.getCustomerId(),
                request.getMergeQuoteId(), request.getMergedIntoQuoteId(), outcome.name(), by, reopened, at));
    }

    private static void requirePending(DesignProjectQuoteRequestJpaEntity request) {
        if (request.mergeState() != MergeAsk.State.PENDING) {
            throw new BusinessException(ErrorCode.QUOTE_MERGE_ASK_NOT_PENDING, "Request " + request.getId()
                    + " is not a merge ask waiting").localized("refusal.quote.mergeAskNotPending");
        }
    }

    /** A merge ask takes approved designs only: the quote needs their SKUs (§4.1). */
    private static void requireApproved(Set<UUID> named, Map<UUID, DesignDraftJpaEntity> designs) {
        List<String> waiting = named.stream().sorted().filter(id -> designs.get(id).getStatus() != DesignStatus.APPROVED)
                .map(UUID::toString).toList();
        if (!waiting.isEmpty()) {
            throw new BusinessException(ErrorCode.DESIGN_NOT_APPROVED, waiting.size() + " design(s) are not approved: "
                    + "a merge ask takes approved designs only", List.of(), Map.of("designIds", waiting),
                    "refusal.quote.mergeDesignNotApproved");
        }
    }

    /** The quote's deal as the project's live deals read it - its lines, where and number; none when it is not live. */
    private Optional<ProjectDeals.Deal> liveDeal(UUID projectId, UUID quoteId) {
        ProjectDeals source = deals.getIfAvailable();
        if (source == null) {
            return Optional.empty();
        }
        return source.liveDeals(List.of(projectId), clock.instant()).getOrDefault(projectId, List.of()).stream()
                .filter(found -> found.quoteId().equals(quoteId)).findFirst();
    }

    private static MergeAsk.OnExisting choiceOf(WhenAsked whenAsked) {
        if (whenAsked == null || whenAsked == WhenAsked.SEPARATE) {
            return null;
        }
        return whenAsked == WhenAsked.ADD ? MergeAsk.OnExisting.ADD : MergeAsk.OnExisting.REPLACE;
    }

    /** What the customer asked, in Vietnamese words: the change request a sent quote takes for them (§4.3). */
    private String feedback(List<DesignProjectQuoteRequestService.LineInput> asked,
                            Map<UUID, DesignDraftJpaEntity> designs) {
        String items = asked.stream().map(line -> messages.getMessage("merge.feedback.line." + (line.whenAlreadyAsked()
                == null || line.whenAlreadyAsked() == WhenAsked.SEPARATE ? "new" : line.whenAlreadyAsked().name()
                .toLowerCase(Locale.ROOT)), new Object[] {designs.get(line.designId()).getName(), line.cartons()},
                VIETNAMESE)).collect(Collectors.joining(", "));
        return messages.getMessage("merge.feedback", new Object[] {items}, VIETNAMESE);
    }

    private static boolean same(List<DesignProjectQuoteRequestLineJpaEntity> before, Map<UUID, Line> planned,
                                DesiredDelivery wishBefore, DesiredDelivery wish) {
        if (!Objects.equals(wishBefore, wish) || before.size() != planned.size()) {
            return false;
        }
        return before.stream().allMatch(l -> {
            Line now = planned.get(l.getDraftId());
            return now != null && now.cartons() == l.getCartons() && now.onExisting() == l.getOnExisting();
        });
    }

    private record Line(int cartons, MergeAsk.OnExisting onExisting) {
    }
}
