package com.stockflow.design.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.persistence.Pages;
import com.stockflow.common.i18n.Messages;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.ReviewRoundStatus;
import com.stockflow.design.internal.entity.DesignProjectJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundDesignJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundJpaEntity;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignProjectJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundDesignJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundJpaRepository;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The Production Coordinator's side of projects' review rounds (kltn-docs 12 §4.10; BR-20): the queue of rounds, each
 * one item; a round opened with its designs side by side; and "Duyệt tất cả", which approves each design still waiting
 * in turn - one that cannot be approved stays waiting and stops none of the others. Each design is decided on its own
 * ({@link DesignReviewService}), and the round closes once every one is ({@link DesignReviewRounds}).
 *
 * <p>The Production Coordinator sees the project's name as context and nothing else of it (BR-17).</p>
 */
@Service
@Transactional(readOnly = true)
public class DesignReviewRoundService {

    private static final Logger log = LoggerFactory.getLogger(DesignReviewRoundService.class);

    private final DesignReviewRoundJpaRepository rounds;
    private final DesignReviewRoundDesignJpaRepository members;
    private final DesignProjectJpaRepository projects;
    private final DesignDraftJpaRepository drafts;
    private final DesignReviewService reviews;
    private final CustomerService customers;
    private final DraftViews views;
    private final Messages messages;

    @SuppressWarnings("java:S107")
    public DesignReviewRoundService(DesignReviewRoundJpaRepository rounds, DesignReviewRoundDesignJpaRepository members,
                                    DesignProjectJpaRepository projects, DesignDraftJpaRepository drafts,
                                    DesignReviewService reviews, CustomerService customers, DraftViews views,
                                    Messages messages) {
        this.rounds = rounds;
        this.members = members;
        this.projects = projects;
        this.drafts = drafts;
        this.reviews = reviews;
        this.customers = customers;
        this.views = views;
        this.messages = messages;
    }

    /**
     * One design of a round and the decision on it, null while it waits. The design as it is now is shown only while
     * it waits or once approved: returned, it is a draft again and its owner's alone, and deleted it is nobody's (BR-03,
     * B38) - its id and outcome remain.
     */
    public record RoundDesign(UUID designId, DesignWorkflowService.DraftView design, String outcome,
                              Instant decidedAt) {
    }

    /** A round as the Production Coordinator reads it. */
    public record RoundView(UUID id, UUID projectId, String projectName, UUID customerId, String customerName,
                            UUID submittedBy, Instant submittedAt, Instant closedAt, List<RoundDesign> designs) {
    }

    /** What "Duyệt tất cả" did to one design: {@code APPROVED}, or why it was not. */
    public record ApprovalOutcome(UUID designId, String outcome, String errorCode, String message) {
    }

    /**
     * The rounds, the one changed last first: the waiting ones, the decided ones, or both when {@code status} is null.
     * A decision on any design of a round counts as a change to it ({@link DesignReviewRounds#decided}).
     */
    public Page<RoundView> queue(ReviewRoundStatus status, Pageable page) {
        Page<DesignReviewRoundJpaEntity> found = rounds.list(status == null ? null : status == ReviewRoundStatus.DECIDED,
                Pages.of(page.getPageNumber(), page.getPageSize()));
        return new PageImpl<>(views(found.getContent()), found.getPageable(), found.getTotalElements());
    }

    public RoundView get(UUID roundId) {
        return views(List.of(rounds.findById(roundId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND))))
                .getFirst();
    }

    /**
     * A design of the round at the version the coordinator saw, with the customer's SKU typed for it (kltn-docs 12
     * §4.5, chốt lại 2026-12-05). Two designs naming one code: the first approved takes it, the other is refused
     * {@code CUSTOMER_SKU_TAKEN} and stays waiting.
     */
    public record ToApprove(UUID id, long version, String customerSku) {
    }

    /**
     * Approves each of {@code designs} - the round's designs at the versions the coordinator saw - that still waits,
     * one after the other, each in a step of its own (BR-09, BR-11). A design that cannot be approved stays waiting,
     * and its reason is in the outcome.
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "design-review-round", resourceId = "#roundId")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<ApprovalOutcome> approveAll(UUID roundId, UUID actor, List<ToApprove> designs) {
        Set<UUID> waiting = members.findByRoundId(roundId).stream().filter(m -> m.getOutcome() == null)
                .map(DesignReviewRoundDesignJpaEntity::getDraftId).collect(Collectors.toSet());
        if (rounds.findById(roundId).isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        List<ApprovalOutcome> outcomes = new ArrayList<>();
        for (var design : designs) {
            if (!waiting.contains(design.id())) {
                outcomes.add(new ApprovalOutcome(design.id(), "SKIPPED", ErrorCode.CONFLICT.name(),
                        "The design does not wait in this round"));
                continue;
            }
            try {
                reviews.decide(design.id(), actor, design.version(), true, null, design.customerSku());
                outcomes.add(new ApprovalOutcome(design.id(), "APPROVED", null, null));
            } catch (BusinessException refused) {
                if (refused.errorCode().isServerFault()) {
                    log.error("Approving design {} of round {} failed", design.id(), roundId, refused);
                }
                // A server fault's own words name files and services: the client gets the code's text instead. A
                // refusal written for people (DESIGN_FILES_OUTDATED to the reviewer) is told in the caller's language,
                // as the single design's review answers it.
                outcomes.add(new ApprovalOutcome(design.id(), "NOT_APPROVED", refused.errorCode().name(),
                        refused.errorCode().isServerFault() || refused.getMessage() == null
                                ? messages.forCode(refused.errorCode())
                                : refused.messageKey() != null ? messages.refusal(refused.messageKey(),
                                        refused.getMessage(), refused.messageArguments())
                                : refused.getMessage()));
            } catch (RuntimeException failed) {
                // A lock timeout, a deadlock, a damaged file: this design stays waiting, the others still go (BR-20).
                log.error("Approving design {} of round {} failed", design.id(), roundId, failed);
                outcomes.add(new ApprovalOutcome(design.id(), "NOT_APPROVED", ErrorCode.INTERNAL_ERROR.name(),
                        messages.forCode(ErrorCode.INTERNAL_ERROR)));
            }
        }
        return outcomes;
    }

    /** A design the Production Coordinator may see: one waiting for review or approved. */
    private static DesignWorkflowService.DraftView visible(DesignWorkflowService.DraftView design) {
        return design != null && (DesignStatus.PENDING_REVIEW.name().equals(design.status())
                || DesignStatus.APPROVED.name().equals(design.status())) ? design : null;
    }

    /** Rounds as read: their designs, projects and customers read once for the lot. */
    private List<RoundView> views(List<DesignReviewRoundJpaEntity> found) {
        if (found.isEmpty()) {
            return List.of();
        }
        Map<UUID, List<DesignReviewRoundDesignJpaEntity>> membersOf = members.findByRoundIdIn(found.stream()
                .map(DesignReviewRoundJpaEntity::getId).toList()).stream()
                .collect(Collectors.groupingBy(DesignReviewRoundDesignJpaEntity::getRoundId));
        Map<UUID, DesignWorkflowService.DraftView> designs = views.of(drafts.findAllById(membersOf.values().stream()
                        .flatMap(List::stream).map(DesignReviewRoundDesignJpaEntity::getDraftId).toList())).stream()
                .collect(Collectors.toMap(DesignWorkflowService.DraftView::id, Function.identity()));
        Map<UUID, DesignProjectJpaEntity> projectsById = projects.findAllById(found.stream()
                        .map(DesignReviewRoundJpaEntity::getProjectId).distinct().toList()).stream()
                .collect(Collectors.toMap(DesignProjectJpaEntity::getId, Function.identity()));
        Map<UUID, String> names = customers.fullNames(projectsById.values().stream()
                .map(DesignProjectJpaEntity::getCustomerId).collect(Collectors.toSet()));
        return found.stream().map(round -> {
            DesignProjectJpaEntity project = projectsById.get(round.getProjectId());
            List<RoundDesign> inRound = membersOf.getOrDefault(round.getId(), List.of()).stream()
                    .sorted(Comparator.comparing(DesignReviewRoundDesignJpaEntity::getDraftId))
                    .map(m -> new RoundDesign(m.getDraftId(), visible(designs.get(m.getDraftId())), m.getOutcome(),
                            m.getDecidedAt()))
                    .toList();
            return new RoundView(round.getId(), project.getId(), project.getName(), project.getCustomerId(),
                    names.get(project.getCustomerId()), round.getSubmittedBy(), round.getSubmittedAt(),
                    round.getClosedAt(), inRound);
        }).toList();
    }
}
