package com.stockflow.design.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.i18n.Messages;
import com.stockflow.common.persistence.Pages;
import com.stockflow.contracts.DesignReviewed;
import com.stockflow.contracts.DesignsForwardedForReview;
import com.stockflow.customer.api.SalesReach;
import com.stockflow.design.api.DesignArtifactRole;
import com.stockflow.design.internal.domain.DesignDecisionType;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.DesignWorkflow;
import com.stockflow.design.internal.domain.ReviewRoundStatus;
import com.stockflow.design.internal.entity.DesignArtifactJpaEntity;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import com.stockflow.design.internal.entity.DesignDocumentJpaEntity;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundDesignJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundJpaEntity;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import com.stockflow.design.internal.repository.DesignDocumentJpaRepository;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignProjectJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundDesignJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundJpaRepository;
import com.stockflow.product.api.PrintConfig;
import com.stockflow.product.api.PrintConfigs;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Sales' step before the Production Coordinator (design-3d-print plan §11): every submitted design waits for Sales
 * first ({@code SALES_REVIEW}), who either forward it to the coordinator ({@code PENDING_REVIEW}) or return it to the
 * customer - commercial questions answered before the technical review. The coordinator sees only what Sales forwarded.
 *
 * <p>Who sees which round (§11.2 rule 8): a salesperson the rounds of the customers they own or cover today
 * ({@code customer :: api SalesReach}); a Sales Manager - who acts for every customer - every round, the customers
 * nobody owns included. Outside that scope a round is answered as if it did not exist.</p>
 *
 * <p>Each design is forwarded in a step of its own, as "Duyệt tất cả" approves (BR-20): one that cannot be forwarded
 * stays with Sales and stops none of the others. Files rendered on an older template or print rule are not forwarded
 * (§11.2 rule 7): only the customer's studio renders them again, so Sales return the design instead. Lock order, as the
 * coordinator's decision: the design, then its round ({@link DesignReviewRounds}).</p>
 */
@Service
@Transactional(readOnly = true)
public class DesignSalesReviewService {

    private static final Logger log = LoggerFactory.getLogger(DesignSalesReviewService.class);

    private final DesignReviewRoundJpaRepository rounds;
    private final DesignReviewRoundDesignJpaRepository members;
    private final DesignProjectJpaRepository projects;
    private final DesignDraftJpaRepository drafts;
    private final DesignDocumentJpaRepository documents;
    private final DesignDecisionJpaRepository decisions;
    private final DesignReviewRoundService roundViews;
    private final DesignReviewRounds reviewRounds;
    private final DesignSubmissionService submissions;
    private final DesignReturns returns;
    private final PrintRules printRules;
    private final PrintConfigs printConfigs;
    private final SalesReach reach;
    private final DraftViews views;
    private final Messages messages;
    private final ApplicationEventPublisher events;
    private final EntityManager entityManager;
    private final TransactionOperations tx;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    public DesignSalesReviewService(DesignReviewRoundJpaRepository rounds, DesignReviewRoundDesignJpaRepository members,
                                    DesignProjectJpaRepository projects, DesignDraftJpaRepository drafts,
                                    DesignDocumentJpaRepository documents, DesignDecisionJpaRepository decisions,
                                    DesignReviewRoundService roundViews, DesignReviewRounds reviewRounds,
                                    DesignSubmissionService submissions, DesignReturns returns, PrintRules printRules,
                                    PrintConfigs printConfigs, SalesReach reach, DraftViews views, Messages messages,
                                    ApplicationEventPublisher events, EntityManager entityManager,
                                    TransactionOperations tx, Clock clock) {
        this.rounds = rounds;
        this.members = members;
        this.projects = projects;
        this.drafts = drafts;
        this.documents = documents;
        this.decisions = decisions;
        this.roundViews = roundViews;
        this.reviewRounds = reviewRounds;
        this.submissions = submissions;
        this.returns = returns;
        this.printRules = printRules;
        this.printConfigs = printConfigs;
        this.reach = reach;
        this.views = views;
        this.messages = messages;
        this.events = events;
        this.entityManager = entityManager;
        this.tx = tx;
        this.clock = clock;
    }

    /** A design of a round at the version Sales saw. */
    public record DesignAtVersion(UUID id, long version) {
    }

    /** What forwarding did to one design: {@code FORWARDED}, or why it was not ({@code NOT_FORWARDED}, {@code SKIPPED}). */
    public record ForwardOutcome(UUID designId, String outcome, String errorCode, String message) {
    }

    /**
     * The rounds {@code actor} may work on, the one changed last first: those where a design still waits for Sales
     * ({@code WAITING}), those where none does any more ({@code DECIDED}), or both when {@code status} is null.
     */
    public Page<DesignReviewRoundService.RoundView> queue(UUID actor, ReviewRoundStatus status, Pageable page) {
        SalesReach.Reach scope = reach.reachOf(actor, null);
        Set<UUID> customers = scope.responsible();
        if (!scope.everyCustomer() && customers.isEmpty()) {
            return Page.empty(Pages.of(page.getPageNumber(), page.getPageSize()));
        }
        Page<DesignReviewRoundJpaEntity> found = rounds.listForSales(scope.everyCustomer(),
                // An IN list is never bound empty: a manager's scope does not read it.
                customers.isEmpty() ? List.of(new UUID(0, 0)) : customers,
                status == null ? null : status == ReviewRoundStatus.DECIDED,
                Pages.of(page.getPageNumber(), page.getPageSize()));
        return new PageImpl<>(roundViews.views(found.getContent(), DesignSalesReviewService::shown),
                found.getPageable(), found.getTotalElements());
    }

    /** A round {@code actor} may work on, read-only, with the same detail as the coordinator's; 404 otherwise. */
    public DesignReviewRoundService.RoundView get(UUID actor, UUID roundId) {
        return roundViews.views(List.of(inScope(actor, roundId)), DesignSalesReviewService::shown).getFirst();
    }

    /**
     * Forwards each of {@code designs} - designs of the round at the versions Sales saw - to the coordinator, each in a
     * step of its own (§11.2 rule 2). The coordinator and the customer are told once, of the designs forwarded.
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "design-review-round", resourceId = "#roundId")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<ForwardOutcome> forward(UUID roundId, UUID actor, List<DesignAtVersion> designs) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        DesignReviewRoundJpaEntity round = tx.execute(status -> inScope(actor, roundId));
        Set<UUID> waiting = members.findByRoundId(roundId).stream().filter(DesignReviewRoundDesignJpaEntity::withSales)
                .map(DesignReviewRoundDesignJpaEntity::getDraftId).collect(Collectors.toSet());
        List<ForwardOutcome> outcomes = new ArrayList<>();
        List<UUID> forwarded = new ArrayList<>();
        Instant at = null;
        for (DesignAtVersion design : designs) {
            if (!waiting.contains(design.id())) {
                outcomes.add(new ForwardOutcome(design.id(), "SKIPPED", ErrorCode.DESIGN_NOT_IN_SALES_REVIEW.name(),
                        messages.forCode(ErrorCode.DESIGN_NOT_IN_SALES_REVIEW)));
                continue;
            }
            try {
                at = tx.execute(status -> forwardOne(design, actor));
                forwarded.add(design.id());
                outcomes.add(new ForwardOutcome(design.id(), "FORWARDED", null, null));
            } catch (BusinessException refused) {
                if (refused.errorCode().isServerFault()) {
                    log.error("Forwarding design {} of round {} failed", design.id(), roundId, refused);
                }
                outcomes.add(new ForwardOutcome(design.id(), "NOT_FORWARDED", refused.errorCode().name(),
                        refused.errorCode().isServerFault() || refused.getMessage() == null
                                ? messages.forCode(refused.errorCode())
                                : refused.messageKey() != null ? messages.refusal(refused.messageKey(),
                                        refused.getMessage(), refused.messageArguments())
                                : refused.getMessage()));
            } catch (RuntimeException failed) {
                log.error("Forwarding design {} of round {} failed", design.id(), roundId, failed);
                outcomes.add(new ForwardOutcome(design.id(), "NOT_FORWARDED", ErrorCode.INTERNAL_ERROR.name(),
                        messages.forCode(ErrorCode.INTERNAL_ERROR)));
            }
        }
        if (!forwarded.isEmpty()) {
            Instant forwardedAt = at;
            DesignProjectJpaEntity project = projects.findById(round.getProjectId()).orElseThrow();
            tx.executeWithoutResult(status -> events.publishEvent(new DesignsForwardedForReview(roundId,
                    project.getId(), project.getCustomerId(), project.getOwnerUserId(), forwarded, actor,
                    forwardedAt)));
        }
        return outcomes;
    }

    /**
     * Returns a design of the round to its customer at {@code version} (§11.2 rule 2): a draft again, with a note,
     * the issues to fix and perhaps another print method offered on its template ({@link DesignReturns}). Its row of
     * the round is closed, returned; resubmitted, it waits for Sales again (rule 6).
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design", resourceId = "#designId")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public DesignWorkflowService.DraftView returnDesign(UUID roundId, UUID designId, UUID actor, long version,
                                                        DesignReturns.Note asked) {
        if (actor == null) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        DesignReturns.Note note = DesignReturns.checked(asked);
        return tx.execute(status -> {
            inScope(actor, roundId);
            DesignDraftJpaEntity draft = lockWithSales(roundId, designId, version);
            returns.requireSuggestionOffered(draft, note);
            draft.returnToDraft(actor, note.note(), clock.instant());
            drafts.saveAndFlush(draft);
            returns.record(draft, actor, DesignDecisionType.SALES_RETURNED, note);
            reviewRounds.salesReturned(designId, actor, draft.getReviewedAt());
            // To the customer a return is a return, whoever made it: the same notice as the coordinator's.
            events.publishEvent(new DesignReviewed(designId, draft.getOwnerUserId(), "RETURNED", draft.getSku(),
                    draft.getReviewedAt()));
            return views.of(draft);
        });
    }

    private Instant forwardOne(DesignAtVersion design, UUID actor) {
        DesignDraftJpaEntity draft = lockWithSales(null, design.id(), design.version());
        requireFilesCurrent(draft);
        draft.forwardToCoordinator();
        drafts.saveAndFlush(draft);
        Instant now = clock.instant();
        DesignReviewRoundDesignJpaEntity member = members.waiting(design.id()).orElseThrow(
                () -> new BusinessException(ErrorCode.DESIGN_NOT_IN_SALES_REVIEW));
        decisions.save(new DesignDecisionJpaEntity(draft, actor, DesignDecisionType.SALES_FORWARDED.name(),
                "Round " + member.getRoundId()));
        reviewRounds.salesForwarded(design.id(), actor, now);
        return now;
    }

    /**
     * The design, locked and read as it is now: a customer's design waiting for Sales - in {@code roundId} when given -
     * at the version Sales saw (BR-11).
     */
    private DesignDraftJpaEntity lockWithSales(UUID roundId, UUID designId, long version) {
        DesignDraftJpaEntity draft = drafts.lockById(designId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        entityManager.refresh(draft);
        if (draft.getTemplateId() == null || draft.getStatus() == DesignStatus.ARCHIVED) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (roundId != null && members.waiting(designId).map(DesignReviewRoundDesignJpaEntity::getRoundId)
                .filter(roundId::equals).isEmpty()) {
            throw new BusinessException(ErrorCode.DESIGN_NOT_IN_SALES_REVIEW);
        }
        DesignWorkflow.requireVersion(draft.getVersion(), version);
        if (draft.getStatus() != DesignStatus.SALES_REVIEW) {
            throw new BusinessException(ErrorCode.DESIGN_NOT_IN_SALES_REVIEW);
        }
        return draft;
    }

    /**
     * The submitted files still fit the layout, the template's print version and the effective print rule (§11.2
     * rule 7; plan §10.1 V1): forwarded files the coordinator could not approve would only come back.
     */
    private void requireFilesCurrent(DesignDraftJpaEntity draft) {
        DesignDocumentJpaEntity layout = documents.findById(draft.getId())
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "The design has no layout"));
        PrintConfig template = printConfigs.byId(draft.getTemplateId())
                .orElseThrow(() -> new BusinessException(ErrorCode.PRINT_CONFIG_NOT_FOUND));
        PrintRules.Rule rule = printRules.effective(draft.getTemplateId(), draft.getPrintMethodCode(),
                draft.getPrintLayout()).orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT,
                        "The print method chosen is not offered for this template any more")
                        .localized("refusal.design.printMethodUnavailable"));
        Map<DesignArtifactRole, DesignArtifactJpaEntity> files = submissions.currentFiles(draft);
        List<String> outdated = DesignSubmissionService.outdatedFiles(files, layout.getChecksum(),
                template.printVersion(), rule.fingerprint());
        if (!outdated.isEmpty()) {
            throw new BusinessException(ErrorCode.DESIGN_FILES_OUTDATED, "The submitted files " + outdated
                    + " no longer match the layout, the template or the print rule", List.of(),
                    Map.of("roles", outdated), "refusal.design.filesOutdatedAtReview");
        }
    }

    /** The round, if {@code actor} acts for its project's customer today (§11.2 rule 8); 404 otherwise. */
    private DesignReviewRoundJpaEntity inScope(UUID actor, UUID roundId) {
        DesignReviewRoundJpaEntity round = rounds.findById(roundId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        UUID customerId = projects.findById(round.getProjectId()).map(DesignProjectJpaEntity::getCustomerId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        SalesReach.Reach scope = reach.reachOf(actor, null);
        if (!scope.everyCustomer() && !scope.responsible().contains(customerId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return round;
    }

    /** A design Sales may see in a round: one waiting for them or the coordinator, or approved. */
    private static DesignWorkflowService.DraftView shown(DesignWorkflowService.DraftView design) {
        return design != null && (DesignStatus.SALES_REVIEW.name().equals(design.status())
                || DesignStatus.PENDING_REVIEW.name().equals(design.status())
                || DesignStatus.APPROVED.name().equals(design.status())) ? design : null;
    }
}
