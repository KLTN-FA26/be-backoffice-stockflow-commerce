package com.stockflow.design.internal.service;

import com.stockflow.common.audit.AuditAction;
import com.stockflow.common.audit.Auditable;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.internal.domain.CustomerDesignRules;
import com.stockflow.design.internal.domain.DesignDecisionType;
import com.stockflow.design.internal.domain.DesignStatus;
import com.stockflow.design.internal.domain.DesignWorkflow;
import com.stockflow.design.internal.entity.DesignDecisionJpaEntity;
import com.stockflow.design.internal.entity.DesignDraftJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundDesignJpaEntity;
import com.stockflow.design.internal.repository.DesignDecisionJpaRepository;
import com.stockflow.design.internal.repository.DesignDraftJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundDesignJpaRepository;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * A customer takes back a design that still waits for Sales (owner item 5, 2026-12-14): it is a draft again, to change
 * and submit later, and its row of the open review round closes {@code WITHDRAWN} - a round whose every design is
 * decided or withdrawn closes as it always did ({@link DesignReviewRounds}).
 *
 * <p>Only before Sales decided it: once forwarded the design is the coordinator's to decide, once returned it is a draft
 * already. The lock order is Sales' forward and return path's - the design's row, then its round's
 * ({@link DesignReviewRounds}) - so a withdrawal racing a Sales decision on the same design waits on the design's lock
 * and the second of the two finds it no longer waiting for Sales: one wins, the other is refused
 * {@code DESIGN_NOT_IN_SALES_REVIEW}.</p>
 *
 * <p>A project quote request riding on the round is left as a Sales return leaves it: untouched - the design is on it
 * still, and resubmitted it is quoted once approved.</p>
 */
@Service
@Transactional
public class DesignWithdrawalService {

    private final DesignDraftJpaRepository drafts;
    private final DesignReviewRoundDesignJpaRepository members;
    private final DesignDecisionJpaRepository decisions;
    private final DesignReviewRounds reviewRounds;
    private final DraftViews views;
    private final EntityManager entityManager;
    private final Clock clock;

    public DesignWithdrawalService(DesignDraftJpaRepository drafts, DesignReviewRoundDesignJpaRepository members,
                                   DesignDecisionJpaRepository decisions, DesignReviewRounds reviewRounds,
                                   DraftViews views, EntityManager entityManager, Clock clock) {
        this.drafts = drafts;
        this.members = members;
        this.decisions = decisions;
        this.reviewRounds = reviewRounds;
        this.views = views;
        this.entityManager = entityManager;
        this.clock = clock;
    }

    /**
     * Withdraws {@code designId}, owned by {@code actor}, at the version the customer saw.
     *
     * @throws BusinessException {@code NOT_FOUND} for anyone but the owner, or a deleted design;
     *         {@code DESIGN_NOT_IN_SALES_REVIEW} when it does not wait for Sales, or Sales already decided its row;
     *         {@code CONFLICT} at another version
     */
    @Auditable(action = AuditAction.UPDATE, resourceType = "design", resourceId = "#designId")
    public DesignWorkflowService.DraftView withdraw(UUID designId, UUID actor, long version) {
        DesignDraftJpaEntity draft = drafts.lockById(designId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        // The lock read may hand back a copy this transaction loaded before: read the row as it is now.
        entityManager.refresh(draft);
        CustomerDesignRules.requireOwner(actor, draft.getOwnerUserId(), draft.getStatus());
        // Status before version, as every customer write checks them: "Sales took it already" is what the studio can
        // act on, a bare version conflict only makes it reload.
        if (draft.getStatus() != DesignStatus.SALES_REVIEW) {
            throw new BusinessException(ErrorCode.DESIGN_NOT_IN_SALES_REVIEW);
        }
        DesignWorkflow.requireVersion(draft.getVersion(), version);
        DesignReviewRoundDesignJpaEntity member = members.waiting(designId)
                .filter(DesignReviewRoundDesignJpaEntity::withSales)
                .orElseThrow(() -> new BusinessException(ErrorCode.DESIGN_NOT_IN_SALES_REVIEW));
        Instant now = clock.instant();
        draft.withdrawToDraft();
        drafts.saveAndFlush(draft);
        decisions.save(new DesignDecisionJpaEntity(draft, actor, DesignDecisionType.WITHDRAWN.name(),
                "Withdrawn by the customer from round " + member.getRoundId()));
        reviewRounds.withdrawn(designId, actor, now);
        return views.of(draft);
    }
}
