package com.stockflow.payment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.common.security.Role;
import com.stockflow.payment.api.HandedOverGoods;
import com.stockflow.payment.api.HandoverBlocks;
import com.stockflow.payment.api.InstallmentOrder;
import com.stockflow.payment.api.InstallmentOrders;
import com.stockflow.payment.internal.domain.HandoverGrant;
import com.stockflow.payment.internal.repository.HandoverGrantRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HandoverGrantServiceTest {
    @Test
    void locksTheOrderBeforeGrantStateAndRefusesChangesAfterAnyBatchHandover() {
        var order = UUID.randomUUID();
        var batch = UUID.randomUUID();
        var user = new CurrentUser(UUID.randomUUID(), "sales", Set.of(Role.SALES_STAFF),
                Set.of(PermissionCode.of("sales-contracts", Action.UPDATE)), DataScope.ALL, Set.of());
        var orders = mock(InstallmentOrders.class);
        var grants = mock(HandoverGrantRepository.class);
        var blocks = mock(HandoverBlocks.class);
        var service = new HandoverGrantService(grants, orders, Clock.systemUTC(),
                mock(com.stockflow.identity.api.IdentityService.class), blocks);
        when(orders.lockForPayment(order)).thenReturn(Optional.of(new InstallmentOrder(order, "SO-1",
                UUID.randomUUID(), "PACKED", "VND", true)));
        when(orders.hasPaymentBatch(order, batch)).thenReturn(true);
        when(orders.handedOverGoods(order)).thenReturn(HandedOverGoods.NONE);
        when(grants.liveBatches(order)).thenReturn(Set.of());
        when(blocks.ofOrder(order, List.of(batch))).thenReturn(Map.of(batch, grantable(batch, true)));
        service.grant(order, batch, "Customer commitment", user);
        var locks = inOrder(orders, grants, blocks);
        locks.verify(orders).lockForPayment(order);
        locks.verify(orders).hasPaymentBatch(order, batch);
        locks.verify(orders).handedOverGoods(order);
        locks.verify(grants).liveBatches(order);
        locks.verify(blocks).ofOrder(order, List.of(batch));
        locks.verify(grants).insert(any());
        when(orders.handedOverGoods(order)).thenReturn(new HandedOverGoods(true, Set.of(batch)));
        assertThatThrownBy(() -> service.revoke(order, batch, user))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.errorCode())
                                .isEqualTo(ErrorCode.HANDOVER_GRANT_CONFLICT));
        verify(grants, never()).revoke(any());
    }

    /**
     * A grant lifts only the batch's own installments before delivery: a batch held back by anything else (on signing,
     * before delivery of the whole order) or by nothing is refused; so is an order that has ended.
     */
    @Test
    void refusesABatchThatIsNotGrantableAndAnOrderThatHasEnded() {
        var order = UUID.randomUUID();
        var batch = UUID.randomUUID();
        var user = new CurrentUser(UUID.randomUUID(), "sales", Set.of(Role.SALES_STAFF),
                Set.of(PermissionCode.of("sales-contracts", Action.UPDATE)), DataScope.ALL, Set.of());
        var orders = mock(InstallmentOrders.class);
        var grants = mock(HandoverGrantRepository.class);
        var blocks = mock(HandoverBlocks.class);
        var service = new HandoverGrantService(grants, orders, Clock.systemUTC(),
                mock(com.stockflow.identity.api.IdentityService.class), blocks);
        when(orders.lockForPayment(order)).thenReturn(Optional.of(new InstallmentOrder(order, "SO-1",
                UUID.randomUUID(), "PACKED", "VND", true)));
        when(orders.hasPaymentBatch(order, batch)).thenReturn(true);
        when(orders.handedOverGoods(order)).thenReturn(HandedOverGoods.NONE);
        when(grants.liveBatches(order)).thenReturn(Set.of());
        when(blocks.ofOrder(order, List.of(batch))).thenReturn(Map.of(batch, grantable(batch, false)));
        assertThatThrownBy(() -> service.grant(order, batch, "Commitment", user))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.errorCode())
                                .isEqualTo(ErrorCode.HANDOVER_GRANT_CONFLICT));
        when(blocks.ofOrder(order, List.of(batch))).thenReturn(Map.of());
        assertThatThrownBy(() -> service.grant(order, batch, "Commitment", user))
                .isInstanceOf(BusinessException.class);
        for (String ended : List.of("RETURNED", "REFUNDED", "CANCELLED", "COMPLETED")) {
            when(orders.lockForPayment(order)).thenReturn(Optional.of(new InstallmentOrder(order, "SO-1",
                    UUID.randomUUID(), ended, "VND", true)));
            assertThatThrownBy(() -> service.grant(order, batch, "Commitment", user)).as(ended)
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> org.assertj.core.api.Assertions.assertThat(e.errorCode())
                                    .isEqualTo(ErrorCode.HANDOVER_GRANT_CONFLICT));
        }
        verify(grants, never()).insert(any());
    }

    private static HandoverBlocks.HandoverBlock grantable(UUID batch, boolean grantable) {
        return new HandoverBlocks.HandoverBlock(batch, new BigDecimal("100"), "VND", List.of(), null, grantable);
    }

    @Test
    void listNamesPeopleAndBatchesInTwoBulkReadsWithTheTotalOfTheFilter() {
        var order = UUID.randomUUID();
        var batch = UUID.randomUUID();
        var granter = UUID.randomUUID();
        var revoker = UUID.randomUUID();
        var at = java.time.Instant.parse("2026-12-05T03:00:00Z");
        var live = new HandoverGrant(UUID.randomUUID(), order, batch, "Commitment", granter, at, null, null);
        var revoked = new HandoverGrant(UUID.randomUUID(), order, batch, "Earlier", granter, at.minusSeconds(60),
                revoker, at.minusSeconds(30));
        var grants = mock(HandoverGrantRepository.class);
        var orders = mock(InstallmentOrders.class);
        var identities = mock(com.stockflow.identity.api.IdentityService.class);
        when(grants.list(order, 0, 2)).thenReturn(java.util.List.of(live, revoked));
        when(grants.count(order)).thenReturn(5L);
        when(identities.displayNames(any())).thenReturn(java.util.Map.of(granter, "Sales A", revoker, "Sales B"));
        when(orders.deliveryBatchLabels(any())).thenReturn(java.util.Map.of(batch, new InstallmentOrders.DeliveryBatchLabel(
                batch, order, "SO-1", 2, java.time.LocalDate.of(2026, 12, 10), java.time.LocalDate.of(2026, 12, 12))));
        var page = new HandoverGrantService(grants, orders, Clock.systemUTC(), identities,
                mock(HandoverBlocks.class)).list(order, 0, 2);
        org.assertj.core.api.Assertions.assertThat(page.totalElements()).isEqualTo(5);
        var first = page.items().getFirst();
        org.assertj.core.api.Assertions.assertThat(first.grantedByName()).isEqualTo("Sales A");
        org.assertj.core.api.Assertions.assertThat(first.revokedByName()).isNull();
        org.assertj.core.api.Assertions.assertThat(first.live()).isTrue();
        org.assertj.core.api.Assertions.assertThat(first.orderNumber()).isEqualTo("SO-1");
        org.assertj.core.api.Assertions.assertThat(first.batchSeq()).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(page.items().get(1).revokedByName()).isEqualTo("Sales B");
        org.assertj.core.api.Assertions.assertThat(page.items().get(1).live()).isFalse();
        verify(identities, org.mockito.Mockito.times(1)).displayNames(any());
        verify(orders, org.mockito.Mockito.times(1)).deliveryBatchLabels(any());
        assertThatThrownBy(() -> new HandoverGrantService(grants, orders, Clock.systemUTC(), identities,
                mock(HandoverBlocks.class))
                .list(order, 0, 201)).isInstanceOf(BusinessException.class);
    }
}
