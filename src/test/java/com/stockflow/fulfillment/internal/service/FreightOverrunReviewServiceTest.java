package com.stockflow.fulfillment.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.security.CurrentUser;
import com.stockflow.common.security.DataScope;
import com.stockflow.common.security.DataScopeContext;
import com.stockflow.common.security.Role;
import com.stockflow.customer.api.CustomerService;
import com.stockflow.fulfillment.internal.domain.FreightOverrunReview;
import com.stockflow.fulfillment.internal.domain.FreightOverrunRule;
import com.stockflow.fulfillment.internal.domain.LoadFreightBudget;
import com.stockflow.fulfillment.internal.entity.DispatchLoadJpaEntity;
import com.stockflow.fulfillment.internal.entity.FreightOverrunReviewJpaEntity;
import com.stockflow.fulfillment.internal.repository.CarrierJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadJpaRepository;
import com.stockflow.fulfillment.internal.repository.DispatchLoadShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.FreightOverrunReviewJpaRepository;
import com.stockflow.fulfillment.internal.repository.LoadPlanVehicleJpaRepository;
import com.stockflow.fulfillment.internal.repository.ShipmentJpaRepository;
import com.stockflow.fulfillment.internal.repository.VehicleTypeJpaRepository;
import com.stockflow.identity.api.IdentityService;
import com.stockflow.order.api.FreightBudgetSettings;
import com.stockflow.order.api.FreightCharges;
import com.stockflow.warehouse.api.WarehouseService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionOperations;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review fixes 2026-12-01 of the freight overrun reviews: deciding a request is held to the decider's warehouse scope,
 * as reading it is (BR-SEC-002) - a request of a load of a warehouse outside the scope is answered as unknown (404), and
 * nothing is decided (approve and reject used to lock and decide any warehouse's request); and a page of the queue
 * works out its trips' budgets in one batch, not one per load (the statements behind the batch are JDBC, which the
 * Hibernate statement count of {@code FreightBookingIntegrationTest#theQueueReadsFlat} does not see).
 */
class FreightOverrunReviewServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-01T03:00:00Z");
    private static final UUID HCM = UUID.randomUUID();
    private static final UUID HANOI = UUID.randomUUID();

    private final FreightOverrunReviewJpaRepository reviews = mock(FreightOverrunReviewJpaRepository.class);
    private final DispatchLoadJpaRepository loads = mock(DispatchLoadJpaRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final LoadFreightBudgets budgets = mock(LoadFreightBudgets.class);
    private final FreightOverrunReviewService service = new FreightOverrunReviewService(reviews, loads,
            mock(DispatchLoadShipmentJpaRepository.class), mock(ShipmentJpaRepository.class),
            mock(LoadPlanVehicleJpaRepository.class), mock(VehicleTypeJpaRepository.class),
            mock(CarrierJpaRepository.class), budgets, mock(FreightBudgetSettings.class),
            mock(CarrierEstimatePreview.class), mock(FreightCharges.class), mock(CustomerService.class),
            mock(IdentityService.class), mock(WarehouseService.class), events, mock(TransactionOperations.class),
            Clock.fixed(NOW, ZoneOffset.UTC));

    private final UUID requester = UUID.randomUUID();
    private final CurrentUser approver = new CurrentUser(UUID.randomUUID(), "approver", Set.of(Role.SALES_MANAGER),
            Set.of(), DataScope.WAREHOUSE, Set.of("HN"), Set.of(HANOI));
    private FreightOverrunReviewJpaEntity row;

    @BeforeEach
    void aRequestOfAnHcmLoad() {
        UUID loadId = UUID.randomUUID();
        FreightOverrunReview review = FreightOverrunReview.request(UUID.randomUUID(), UUID.randomUUID(), loadId, "LD-1",
                UUID.randomUUID(), new BigDecimal("2300000"), FreightOverrunRule.PriceSource.DISPATCHER, null, null,
                new LoadFreightBudget(new BigDecimal("1760000"), LoadFreightBudget.Status.FULL, 1, 0, List.of()),
                new BigDecimal("10"), "Mưa bão", requester, NOW);
        row = new FreightOverrunReviewJpaEntity(review.snapshot());
        when(reviews.lockById(row.getId())).thenReturn(Optional.of(row));
        DispatchLoadJpaEntity load = mock(DispatchLoadJpaEntity.class);
        when(load.getWarehouseId()).thenReturn(HCM);
        when(loads.findById(loadId)).thenReturn(Optional.of(load));
        // The permission aspect sets the scope of a guarded call: an approver limited to Ha Noi.
        DataScopeContext.set(DataScope.WAREHOUSE, approver);
    }

    @AfterEach
    void clearTheScope() {
        DataScopeContext.clear();
    }

    @Test
    @DisplayName("approve and reject of another warehouse's request: 404 FREIGHT_OVERRUN_REVIEW_NOT_FOUND, nothing "
            + "decided, nothing published")
    void outOfScopeIsUnknown() {
        BusinessException approve = catchThrowableOfType(BusinessException.class,
                () -> service.approve(row.getId(), row.getVersion(), null, approver));
        BusinessException reject = catchThrowableOfType(BusinessException.class,
                () -> service.reject(row.getId(), row.getVersion(), "Đắt", approver));

        assertThat(approve.errorCode()).isEqualTo(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_FOUND);
        assertThat(reject.errorCode()).isEqualTo(ErrorCode.FREIGHT_OVERRUN_REVIEW_NOT_FOUND);
        assertThat(row.getStatus()).isEqualTo(FreightOverrunReview.Status.REQUESTED);
        verify(reviews, never()).saveAndFlush(any());
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("a page of approved requests on three trips works their budgets out in one batch call, never per load")
    void theQueueBatchesTheBudgets() {
        DataScopeContext.clear();
        List<FreightOverrunReviewJpaEntity> approved = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            FreightOverrunReview review = FreightOverrunReview.request(UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID(), "LD-" + i, UUID.randomUUID(), new BigDecimal("2300000"),
                    FreightOverrunRule.PriceSource.DISPATCHER, null, null, new LoadFreightBudget(
                            new BigDecimal("1760000"), LoadFreightBudget.Status.FULL, 1, 0, List.of()),
                    new BigDecimal("10"), "Mưa", requester, NOW);
            review.approve(approver.userId(), null, NOW);
            approved.add(new FreightOverrunReviewJpaEntity(review.snapshot()));
        }
        when(reviews.findAll(any(org.springframework.data.jpa.domain.Specification.class),
                any(org.springframework.data.domain.Pageable.class)))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(approved));

        assertThat(service.list("APPROVED", null, 0, 20).items()).hasSize(3);

        verify(budgets, org.mockito.Mockito.times(1)).ofLoads(org.mockito.ArgumentMatchers.argThat(ids ->
                ids.size() == 3));
        verify(budgets, never()).of(any());
    }
}
