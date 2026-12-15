package com.stockflow.design.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.design.internal.domain.ProjectEventType;
import com.stockflow.design.internal.entity.DesignProjectEventJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundDesignJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundJpaEntity;
import com.stockflow.design.internal.repository.DesignProjectEventJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundDesignJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundJpaRepository;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * What a decision on a design does to the project review round it waits in, if any (kltn-docs 12 BR-20): records the
 * Sales step's outcome or the coordinator's (design-3d-print plan §11), and closes the round once every design in it
 * has an outcome - approved, or returned at either step ({@code BATCH_CLOSED} in the project's history). Runs
 * in the decision's own transaction, after the design's lock and under the round's, so two decisions in one round are
 * counted one after the other.
 */
@Component
class DesignReviewRounds {

    private final DesignReviewRoundJpaRepository rounds;
    private final DesignReviewRoundDesignJpaRepository members;
    private final DesignProjectEventJpaRepository history;
    private final EntityManager entityManager;

    DesignReviewRounds(DesignReviewRoundJpaRepository rounds, DesignReviewRoundDesignJpaRepository members,
                       DesignProjectEventJpaRepository history, EntityManager entityManager) {
        this.rounds = rounds;
        this.members = members;
        this.history = history;
        this.entityManager = entityManager;
    }

    /**
     * {@code designId} was {@code outcome} ({@code APPROVED} or {@code RETURNED}) by the coordinator {@code actor} at
     * {@code at}; Sales forwarded it before ({@link DesignReviewRoundDesignJpaEntity#decide}).
     */
    void decided(UUID designId, String outcome, UUID actor, Instant at) {
        record(designId, actor, at, member -> member.decide(outcome, at));
    }

    /** Sales forwarded {@code designId} to the coordinator: the round waits for them on it (plan §11.2 rule 2). */
    void salesForwarded(UUID designId, UUID actor, Instant at) {
        record(designId, actor, at, member -> member.salesForward(actor, at));
    }

    /**
     * Sales returned {@code designId} to its customer: its row is closed, returned, and the round closes if it was the
     * last one waiting - at either step (plan §11.2 rule 5).
     */
    void salesReturned(UUID designId, UUID actor, Instant at) {
        record(designId, actor, at, member -> member.salesReturn(actor, at));
    }

    /**
     * The customer withdrew {@code designId} before Sales decided it: its row is closed, withdrawn, and the round
     * closes if it was the last one waiting, as after any other outcome (owner item 5).
     */
    void withdrawn(UUID designId, UUID actor, Instant at) {
        record(designId, actor, at, member -> member.withdraw(at));
    }

    /**
     * The open row of {@code designId}, if any, under its round's lock: {@code step} applied to it, the round touched,
     * and closed once every design in it has an outcome ({@code BATCH_CLOSED} in the project's history).
     */
    private void record(UUID designId, UUID actor, Instant at,
                        java.util.function.Consumer<DesignReviewRoundDesignJpaEntity> step) {
        DesignReviewRoundDesignJpaEntity member = members.waiting(designId).orElse(null);
        if (member == null) {
            return;
        }
        DesignReviewRoundJpaEntity round = rounds.lockById(member.getRoundId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        entityManager.refresh(round);
        entityManager.refresh(member);
        step.accept(member);
        members.saveAndFlush(member);
        List<DesignReviewRoundDesignJpaEntity> all = members.findByRoundId(round.getId());
        // The round is news to the list - changed last first - whether this decision closed it or others still wait.
        round.decisionMadeAt(at);
        boolean allDecided = all.stream().allMatch(m -> m.getOutcome() != null);
        if (allDecided) {
            round.close(at);
        }
        rounds.saveAndFlush(round);
        if (allDecided) {
            history.save(new DesignProjectEventJpaEntity(round.getProjectId(), actor,
                    ProjectEventType.BATCH_CLOSED.name(), "Round " + round.getId() + ": " + all.stream()
                    .sorted(Comparator.comparing(DesignReviewRoundDesignJpaEntity::getDraftId))
                    .map(m -> m.getDraftId() + " " + m.getOutcome()).collect(Collectors.joining("; "))));
        }
    }
}
