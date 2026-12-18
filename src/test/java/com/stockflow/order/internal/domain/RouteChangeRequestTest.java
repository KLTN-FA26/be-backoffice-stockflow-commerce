package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.stockflow.order.internal.domain.PricingRequestTest.ACCOUNTANT;
import static com.stockflow.order.internal.domain.PricingRequestTest.COORDINATOR;
import static com.stockflow.order.internal.domain.PricingRequestTest.NOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link RouteChangeRequest}: a costed route changes only through a costed change, approved when a cost rose. */
class RouteChangeRequestTest {

    static final UUID MANAGER = Identifiers.newId();
    static final UUID OTHER_PRODUCER = Identifiers.newId();

    static PricingRequest costed() {
        PricingRequest request = PricingRequestTest.routed();
        request.enterCosts(PricingRequestTest.costs(request, 1_200), LocalDate.of(2027, 3, 31), null,
                Identifiers::newId, ACCOUNTANT, NOW);
        return request;
    }

    static Map<UUID, UUID> firstLineTo(PricingRequest request, UUID producer) {
        Map<UUID, UUID> byLine = new HashMap<>();
        byLine.put(request.lines().getFirst().id(), producer);
        return byLine;
    }

    static Map<UUID, BigDecimal> costOfFirst(PricingRequest request, long cost) {
        return Map.of(request.lines().getFirst().id(), BigDecimal.valueOf(cost));
    }

    @Test
    void aProducerChangeTouchesOnlyItsLine() {
        PricingRequest request = costed();

        RouteChangeRequest change = RouteChangeRequest.ask(Identifiers.newId(), request, null,
                firstLineTo(request, OTHER_PRODUCER), false, "Xuong cu het cong suat", COORDINATOR, NOW);

        assertThat(change.status()).isEqualTo(RouteChangeStatus.REQUESTED);
        assertThat(change.fromRouteId()).isEqualTo(request.currentRoute().orElseThrow().id());
        assertThat(change.warehouseId()).isNull();
        assertThat(change.lines()).singleElement().satisfies(l -> {
            assertThat(l.pricingRequestLineId()).isEqualTo(request.lines().getFirst().id());
            assertThat(l.producerId()).isEqualTo(OTHER_PRODUCER);
        });
    }

    @Test
    void aWarehouseChangeTouchesEveryLine() {
        PricingRequest request = costed();

        RouteChangeRequest change = RouteChangeRequest.ask(Identifiers.newId(), request, Identifiers.newId(), Map.of(),
                false, "Doi kho", COORDINATOR, NOW);

        assertThat(change.lines()).hasSize(request.lines().size());
    }

    @Test
    void aChangeIsAskedOnlyOfACostedRequestWithNoneOpen() {
        PricingRequest routed = PricingRequestTest.routed();
        assertThatThrownBy(() -> RouteChangeRequest.ask(Identifiers.newId(), routed, null,
                firstLineTo(routed, OTHER_PRODUCER), false, "x", COORDINATOR, NOW))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.ROUTE_CHANGE_NOT_ALLOWED);
                    assertThat(e.details()).containsEntry("reason", "NOT_COSTED");
                });

        PricingRequest costed = costed();
        assertThatThrownBy(() -> RouteChangeRequest.ask(Identifiers.newId(), costed, null,
                firstLineTo(costed, OTHER_PRODUCER), true, "x", COORDINATOR, NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.details()).containsEntry("reason", "ALREADY_OPEN"));
        assertThatThrownBy(() -> RouteChangeRequest.ask(Identifiers.newId(), costed, null,
                firstLineTo(costed, PricingRequestTest.PRODUCER), false, "x", COORDINATOR, NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.details()).containsEntry("reason", "NOTHING_CHANGES"));
    }

    @Test
    void aCheaperRouteAppliesWithoutApproval() {
        PricingRequest request = costed();
        RouteChangeRequest change = RouteChangeRequest.ask(Identifiers.newId(), request, null,
                firstLineTo(request, OTHER_PRODUCER), false, "Re hon", COORDINATOR, NOW);

        boolean rose = change.cost(costOfFirst(request, 1_200), costOfFirst(request, 1_100), LocalDate.of(2027, 3, 31),
                null, ACCOUNTANT, NOW);
        UUID route = Identifiers.newId();
        change.applyWithoutApproval(route);

        assertThat(rose).isFalse();
        assertThat(change.status()).isEqualTo(RouteChangeStatus.APPLIED);
        assertThat(change.appliedRouteId()).isEqualTo(route);
        assertThat(change.decidedBy()).isNull();
    }

    @Test
    void aDearerRouteWaitsForAnotherPersonsApproval() {
        PricingRequest request = costed();
        RouteChangeRequest change = RouteChangeRequest.ask(Identifiers.newId(), request, null,
                firstLineTo(request, OTHER_PRODUCER), false, "Xuong moi", COORDINATOR, NOW);

        boolean rose = change.cost(costOfFirst(request, 1_200), costOfFirst(request, 1_500), LocalDate.of(2027, 3, 31),
                null, ACCOUNTANT, NOW);

        assertThat(rose).isTrue();
        assertThat(change.status()).isEqualTo(RouteChangeStatus.AWAITING_APPROVAL);
        assertThatThrownBy(() -> change.applyWithoutApproval(Identifiers.newId()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> change.approve(ACCOUNTANT, null, Identifiers.newId(), NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ROUTE_CHANGE_SAME_PERSON));
        assertThatThrownBy(() -> change.approve(COORDINATOR, null, Identifiers.newId(), NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ROUTE_CHANGE_SAME_PERSON));

        change.approve(MANAGER, "Dong y", Identifiers.newId(), NOW);
        assertThat(change.status()).isEqualTo(RouteChangeStatus.APPLIED);
        assertThat(change.decidedBy()).isEqualTo(MANAGER);
    }

    @Test
    void aCurrentCostThatMovedSinceTheCostingIsStale() {
        PricingRequest request = costed();
        RouteChangeRequest change = RouteChangeRequest.ask(Identifiers.newId(), request, null,
                firstLineTo(request, OTHER_PRODUCER), false, "Xuong moi", COORDINATOR, NOW);
        change.cost(costOfFirst(request, 1_200), costOfFirst(request, 1_500), LocalDate.of(2027, 3, 31), null,
                ACCOUNTANT, NOW);

        assertThatThrownBy(() -> change.requireCurrentUnchanged(costOfFirst(request, 1_300)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ROUTE_CHANGE_STALE));
        change.requireCurrentUnchanged(costOfFirst(request, 1_200));
    }

    @Test
    void aLineWithoutACostIsRefusedAndAWithdrawnChangeIsOver() {
        PricingRequest request = costed();
        RouteChangeRequest change = RouteChangeRequest.ask(Identifiers.newId(), request, Identifiers.newId(), Map.of(),
                false, "Doi kho", COORDINATOR, NOW);

        assertThatThrownBy(() -> change.cost(costOfFirst(request, 1_200), costOfFirst(request, 1_100),
                LocalDate.of(2027, 3, 31), null, ACCOUNTANT, NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_COSTS_INCOMPLETE));

        change.withdraw(COORDINATOR, "Khong can nua", NOW);
        assertThat(change.status()).isEqualTo(RouteChangeStatus.WITHDRAWN);
        assertThatThrownBy(() -> change.withdraw(COORDINATOR, "again", NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.ROUTE_CHANGE_NOT_ALLOWED));
    }

    @Test
    void theAppliedChangeGivesTheRequestANewRouteVersion() {
        PricingRequest request = costed();
        RouteChangeRequest change = RouteChangeRequest.ask(Identifiers.newId(), request, null,
                firstLineTo(request, OTHER_PRODUCER), false, "Xuong moi", COORDINATOR, NOW);
        PricingRequest.RouteFacts facts = new PricingRequest.RouteFacts(true, null, Map.of(
                PricingRequestTest.PRODUCER, new PricingRequest.ProducerFacts(true, true),
                OTHER_PRODUCER, new PricingRequest.ProducerFacts(true, true)), java.util.List.of());

        PricingRoute route = request.changeRoute(Identifiers.newId(), change, facts, COORDINATOR, NOW);

        assertThat(route.routeNo()).isEqualTo(2);
        assertThat(route.cause()).isEqualTo(PricingRoute.Cause.CHANGE);
        assertThat(route.routeChangeRequestId()).isEqualTo(change.id());
        assertThat(route.producerOf(request.lines().getFirst().id())).contains(OTHER_PRODUCER);
        assertThat(route.producerOf(request.lines().get(1).id())).contains(PricingRequestTest.PRODUCER);
        assertThat(request.status()).isEqualTo(PricingRequestStatus.COSTED);
    }
}
