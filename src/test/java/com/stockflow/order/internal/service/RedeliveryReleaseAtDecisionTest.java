package com.stockflow.order.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.contracts.DeliveryFailureCaseChanged;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WF-05 redelivery (team decision 2026-12-03): Sales' decision to deliver again on a trip of their own, every carton
 * still in the dispatch area, releases the goods at once - straight to the carton check; anything else waits for the
 * warehouse manager, and a release refused now never undoes the decision.
 */
class RedeliveryReleaseAtDecisionTest {

    private final OrderReleaseService releases = mock(OrderReleaseService.class);
    private final RedeliveryReleaseAtDecision listener = new RedeliveryReleaseAtDecision(releases);
    private final UUID order = UUID.randomUUID();
    private final UUID caseId = UUID.randomUUID();
    private final UUID warehouse = UUID.randomUUID();
    private final UUID sales = UUID.randomUUID();

    private DeliveryFailureCaseChanged moved(String status) {
        return new DeliveryFailureCaseChanged(UUID.randomUUID(), caseId, order, "SO-1", UUID.randomUUID(), status,
                Instant.parse("2026-12-03T03:00:00Z"));
    }

    @Test
    @DisplayName("decided, releasable now from the dispatch area: released as the deciding Sales user")
    void releasedAtTheDecision() {
        when(releases.releasableAtDecision(order, caseId))
                .thenReturn(Optional.of(new OrderReleaseService.AtDecision(warehouse, sales)));

        listener.on(moved("REDELIVERY"));

        verify(releases).release(order, warehouse, sales);
    }

    @Test
    @DisplayName("not releasable at the decision (a carton put away, a batch on its way out): left to the manager")
    void leftToTheWarehouseManager() {
        when(releases.releasableAtDecision(order, caseId)).thenReturn(Optional.empty());

        listener.on(moved("REDELIVERY"));

        verify(releases, never()).release(any(), any(), any());
    }

    @Test
    @DisplayName("a release refused now is swallowed: the decision stands, the warehouse manager releases later")
    void aRefusedReleaseLeavesTheDecision() {
        when(releases.releasableAtDecision(order, caseId))
                .thenReturn(Optional.of(new OrderReleaseService.AtDecision(warehouse, sales)));
        when(releases.release(order, warehouse, sales)).thenThrow(new BusinessException(
                ErrorCode.DELIVERY_FAILURE_BATCH_IN_FLIGHT, "a batch is on its way out"));

        assertThatCode(() -> listener.on(moved("REDELIVERY"))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("any other move of a case (opened, withdrawn, delivered again) releases nothing")
    void otherMovesAreIgnored() {
        listener.on(moved("OPEN"));
        listener.on(moved("REDELIVERED"));

        verify(releases, never()).releasableAtDecision(any(), any());
    }
}
