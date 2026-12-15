package com.stockflow.design.internal.service;

import com.stockflow.design.internal.entity.DesignReviewRoundDesignJpaEntity;
import com.stockflow.design.internal.entity.DesignReviewRoundJpaEntity;
import com.stockflow.design.internal.repository.DesignProjectEventJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundDesignJpaRepository;
import com.stockflow.design.internal.repository.DesignReviewRoundJpaRepository;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A decision on a design of a review round is news to the round (SORT-COL-0303: the list comes by the row changed last):
 * the round is stamped whether the decision closed it or others still wait.
 */
class DesignReviewRoundsTest {

    private final DesignReviewRoundJpaRepository rounds = mock(DesignReviewRoundJpaRepository.class);
    private final DesignReviewRoundDesignJpaRepository members = mock(DesignReviewRoundDesignJpaRepository.class);
    private final DesignProjectEventJpaRepository history = mock(DesignProjectEventJpaRepository.class);
    private final DesignReviewRounds reviewRounds = new DesignReviewRounds(rounds, members, history,
            mock(EntityManager.class));

    private final UUID actor = UUID.randomUUID();
    private final Instant at = Instant.parse("2026-12-05T08:00:00Z");

    @Test
    void aDecisionWhileOthersStillWaitMarksTheRoundChangedButLeavesItOpen() {
        UUID roundId = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        var round = new DesignReviewRoundJpaEntity(UUID.randomUUID(), actor, at.minusSeconds(3600), "IMAGE-RIGHTS/1");
        var decided = new DesignReviewRoundDesignJpaEntity(roundId, first);
        decided.salesForward(actor, at.minusSeconds(60));
        var waiting = new DesignReviewRoundDesignJpaEntity(roundId, UUID.randomUUID());
        when(members.waiting(first)).thenReturn(Optional.of(decided));
        when(rounds.lockById(decided.getRoundId())).thenReturn(Optional.of(round));
        when(members.findByRoundId(round.getId())).thenReturn(List.of(decided, waiting));

        reviewRounds.decided(first, "APPROVED", actor, at);

        assertThat(round.getLastModifiedAt()).isEqualTo(at);
        assertThat(round.getClosedAt()).isNull();
        verify(rounds).saveAndFlush(round);
        verify(history, never()).save(any());
    }

    @Test
    void theDecisionThatSettlesTheLastDesignClosesTheRoundAndMarksItChanged() {
        UUID last = UUID.randomUUID();
        var round = new DesignReviewRoundJpaEntity(UUID.randomUUID(), actor, at.minusSeconds(3600), "IMAGE-RIGHTS/1");
        var member = new DesignReviewRoundDesignJpaEntity(round.getId(), last);
        member.salesForward(actor, at.minusSeconds(60));
        when(members.waiting(last)).thenReturn(Optional.of(member));
        when(rounds.lockById(member.getRoundId())).thenReturn(Optional.of(round));
        when(members.findByRoundId(round.getId())).thenReturn(List.of(member));

        reviewRounds.decided(last, "RETURNED", actor, at);

        assertThat(round.getLastModifiedAt()).isEqualTo(at);
        assertThat(round.getClosedAt()).isEqualTo(at);
        verify(history).save(any());
    }

    @Test
    void aSalesForwardKeepsTheRoundOpenForTheCoordinator() {
        UUID design = UUID.randomUUID();
        var round = new DesignReviewRoundJpaEntity(UUID.randomUUID(), actor, at.minusSeconds(3600), "IMAGE-RIGHTS/1");
        var member = new DesignReviewRoundDesignJpaEntity(round.getId(), design);
        when(members.waiting(design)).thenReturn(Optional.of(member));
        when(rounds.lockById(member.getRoundId())).thenReturn(Optional.of(round));
        when(members.findByRoundId(round.getId())).thenReturn(List.of(member));

        reviewRounds.salesForwarded(design, actor, at);

        assertThat(member.getSalesOutcome()).isEqualTo("FORWARDED");
        assertThat(member.withCoordinator()).isTrue();
        assertThat(round.getClosedAt()).isNull();
        verify(history, never()).save(any());
    }

    /** Plan §11.2 rule 5: a round closes once every design is approved or returned, at either step. */
    @Test
    void aSalesReturnOfTheLastDesignStillWaitingClosesTheRound() {
        UUID returned = UUID.randomUUID();
        var round = new DesignReviewRoundJpaEntity(UUID.randomUUID(), actor, at.minusSeconds(3600), "IMAGE-RIGHTS/1");
        var approved = new DesignReviewRoundDesignJpaEntity(round.getId(), UUID.randomUUID());
        approved.salesForward(actor, at.minusSeconds(600));
        approved.decide("APPROVED", at.minusSeconds(300));
        var member = new DesignReviewRoundDesignJpaEntity(round.getId(), returned);
        when(members.waiting(returned)).thenReturn(Optional.of(member));
        when(rounds.lockById(member.getRoundId())).thenReturn(Optional.of(round));
        when(members.findByRoundId(round.getId())).thenReturn(List.of(approved, member));

        reviewRounds.salesReturned(returned, actor, at);

        assertThat(member.getSalesOutcome()).isEqualTo("RETURNED");
        assertThat(member.getOutcome()).isEqualTo("RETURNED");
        assertThat(member.getDecidedAt()).isEqualTo(member.getSalesDecidedAt());
        assertThat(round.getClosedAt()).isEqualTo(at);
        verify(history).save(any());
    }

    /** Owner item 5: a withdrawn design is settled for the round; the last one waiting closes it, with no Sales outcome. */
    @Test
    void aWithdrawalOfTheLastDesignStillWaitingClosesTheRoundWithNoSalesOutcome() {
        UUID withdrawn = UUID.randomUUID();
        var round = new DesignReviewRoundJpaEntity(UUID.randomUUID(), actor, at.minusSeconds(3600), "IMAGE-RIGHTS/1");
        var returned = new DesignReviewRoundDesignJpaEntity(round.getId(), UUID.randomUUID());
        returned.salesReturn(actor, at.minusSeconds(300));
        var member = new DesignReviewRoundDesignJpaEntity(round.getId(), withdrawn);
        when(members.waiting(withdrawn)).thenReturn(Optional.of(member));
        when(rounds.lockById(member.getRoundId())).thenReturn(Optional.of(round));
        when(members.findByRoundId(round.getId())).thenReturn(List.of(returned, member));

        reviewRounds.withdrawn(withdrawn, actor, at);

        assertThat(member.getOutcome()).isEqualTo("WITHDRAWN");
        assertThat(member.getSalesOutcome()).isNull();
        assertThat(member.roundState()).isEqualTo("WITHDRAWN");
        assertThat(round.getClosedAt()).isEqualTo(at);
        verify(history).save(any());
    }

    @Test
    void onlyADesignStillWithSalesIsWithdrawn() {
        var member = new DesignReviewRoundDesignJpaEntity(UUID.randomUUID(), UUID.randomUUID());
        member.salesForward(actor, at);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> member.withdraw(at))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void theCoordinatorCannotDecideWhatSalesHaveNotForwarded() {
        var member = new DesignReviewRoundDesignJpaEntity(UUID.randomUUID(), UUID.randomUUID());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> member.decide("APPROVED", at))
                .isInstanceOf(IllegalStateException.class);
    }
}
