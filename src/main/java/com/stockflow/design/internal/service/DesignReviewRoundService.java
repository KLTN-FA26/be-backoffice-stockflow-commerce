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
     * One design of a round, the Sales step's outcome on it ({@code FORWARDED}, {@code RETURNED}, null while it waits
     * for Sales; design-3d-print plan §11) and the decision on it (null while it waits; a Sales return is a return
     * too; {@code WITHDRAWN} when its customer took it back before Sales decided, with no Sales outcome).
     * {@code roundState} is where the design stands in THIS round - {@code SALES_REVIEW}, {@code PENDING_REVIEW},
     * {@code APPROVED}, {@code RETURNED} or {@code WITHDRAWN} - read from the round's row, never from the design's status today: a design
     * returned here and approved in a later round is still returned here. The design as it is now is shown only to
     * whom it waits for or once approved in this round: returned, it is a draft again and its owner's alone, whatever
     * became of it since, and deleted it is nobody's (BR-03, B38) - its id and outcomes remain.
     */
    public record RoundDesign(UUID designId, DesignWorkflowService.DraftView design, String outcome,
                              Instant decidedAt, String salesOutcome, Instant salesDecidedAt, UUID salesDecidedBy,
                              String roundState) {
    }

    /**
     * A round as the Production Coordinator or Sales read it. {@code imageRightsTerms} is the wording of the
     * commitment the customer agreed to when submitting it (task 3.6), by {@code submittedBy} at {@code submittedAt}.
     */
    public record RoundView(UUID id, UUID projectId, String projectName, UUID customerId, String customerName,
                            UUID submittedBy, Instant submittedAt, Instant closedAt, List<RoundDesign> designs,
                            String imageRightsTerms) {
    }

    /** What "Duyệt tất cả" did to one design: {@code APPROVED}, or why it was not. */
    public record ApprovalOutcome(UUID designId, String outcome, String errorCode, String message) {
    }

    /**
     * The rounds Sales forwarded a design of (plan §11.1), the one changed last first: those where a forwarded design
     * waits for the coordinator, those where none does any more, or both when {@code status} is null. A decision on any
     * design of a round counts as a change to it ({@link DesignReviewRounds}).
     */
    public Page<RoundView> queue(ReviewRoundStatus status, Pageable page) {
        Page<DesignReviewRoundJpaEntity> found = rounds.list(status == null ? null : status == ReviewRoundStatus.DECIDED,
                Pages.of(page.getPageNumber(), page.getPageSize()));
        return new PageImpl<>(views(found.getContent(), DesignReviewRoundService::visible), found.getPageable(),
                found.getTotalElements());
    }

    /** A round the coordinator may open: one Sales forwarded a design of (plan §11.1); 404 otherwise. */
    public RoundView get(UUID roundId) {
        DesignReviewRoundJpaEntity round = rounds.findById(roundId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if (members.findByRoundId(roundId).stream()
                .noneMatch(m -> DesignReviewRoundDesignJpaEntity.FORWARDED.equals(m.getSalesOutcome()))) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return views(List.of(round), DesignReviewRoundService::visible).getFirst();
    }

    /**
     * A design of the round at the version the coordinator saw, with the customer's SKU typed for it (kltn-docs 12
     * §4.5, chốt lại 2026-12-05) and the colours confirmed for it (design-3d-print plan §10.1 V6: "Duyệt tất cả" carries
     * each design's own). Two designs naming one code: the first approved takes it, the other is refused
     * {@code CUSTOMER_SKU_TAKEN} and stays waiting.
     */
    public record ToApprove(UUID id, long version, String customerSku, DesignReviewService.Confirmation confirmation) {
    }

    /**
     * Approves each of {@code designs} - the round's designs at the versions the coordinator saw - that still waits,
     * one after the other, each in a step of its own (BR-09, BR-11). A design that cannot be approved stays waiting,
     * and its reason is in the outcome.
     */
    @Auditable(action = AuditAction.APPROVE, resourceType = "design-review-round", resourceId = "#roundId")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<ApprovalOutcome> approveAll(UUID roundId, UUID actor, List<ToApprove> designs) {
        // Only what Sales forwarded waits for the coordinator (plan §11.1).
        Set<UUID> waiting = members.findByRoundId(roundId).stream()
                .filter(DesignReviewRoundDesignJpaEntity::withCoordinator)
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
                reviews.approve(design.id(), actor, design.version(), null, design.customerSku(),
                        design.confirmation());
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

    /**
     * A design the Production Coordinator may see: one waiting for review or approved - not one still waiting for Sales
     * (plan §11.1).
     */
    private static DesignWorkflowService.DraftView visible(DesignWorkflowService.DraftView design) {
        return design != null && (DesignStatus.PENDING_REVIEW.name().equals(design.status())
                || DesignStatus.APPROVED.name().equals(design.status())) ? design : null;
    }

    /**
     * Rounds as read: their designs, projects and customers read once for the lot; each design shown as
     * {@code shown} lets the reader see it (null hides it, its id and outcomes remain).
     */
    List<RoundView> views(List<DesignReviewRoundJpaEntity> found,
                          java.util.function.UnaryOperator<DesignWorkflowService.DraftView> shown) {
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
                    .map(m -> new RoundDesign(m.getDraftId(),
                            // A row returned or withdrawn shows no design: what the customer made of it since is not
                            // this round's.
                            m.returned() || m.withdrawn() ? null : shown.apply(designs.get(m.getDraftId())),
                            m.getOutcome(), m.getDecidedAt(), m.getSalesOutcome(), m.getSalesDecidedAt(),
                            m.getSalesDecidedBy(), m.roundState()))
                    .toList();
            return new RoundView(round.getId(), project.getId(), project.getName(), project.getCustomerId(),
                    names.get(project.getCustomerId()), round.getSubmittedBy(), round.getSubmittedAt(),
                    round.getClosedAt(), inRound, round.getImageRightsTerms());
        }).toList();
    }
}
