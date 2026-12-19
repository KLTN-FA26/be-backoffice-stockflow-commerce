package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link PricingRequest}: the deal's pricing request from Sales' confirmation through routing and costing (quote rework
 * 18/12). The database states the same rules again; {@code tools/db/qa/99_pricing_request*.sql} checks that side.
 */
class PricingRequestTest {

    static final Instant NOW = Instant.parse("2026-12-21T02:00:00Z"); // a Monday, 09:00 in Vietnam
    static final UUID CUSTOMER = Identifiers.newId();
    static final UUID PROJECT = Identifiers.newId();
    static final UUID SALES = Identifiers.newId();
    static final UUID COORDINATOR = Identifiers.newId();
    static final UUID ACCOUNTANT = Identifiers.newId();
    static final UUID WAREHOUSE = Identifiers.newId();
    static final UUID PRODUCER = Identifiers.newId();

    static PricingDeliveryAddress address() {
        return new PricingDeliveryAddress(null, "Nguyen Van Nhan", "0901234567", "12 Nguyen Hue", null, "26734",
                "Phuong Ben Nghe", "79", "Thanh pho Ho Chi Minh", "VN", null, null);
    }

    static PricingRequest.LineDraft line(String sku, int cartons, List<Integer> split) {
        return new PricingRequest.LineDraft(Identifiers.newId(), Identifiers.newId(), sku, Identifiers.newId(), null,
                Identifiers.newId(), 50, cartons, split, null);
    }

    static PricingRequest.Draft draft(int batches, PricingRequest.LineDraft... lines) {
        return new PricingRequest.Draft(CUSTOMER, PROJECT, PricingRequestSource.REORDER, null, null, null, null, batches,
                null, List.of(), address(), null, List.of(lines), SALES);
    }

    static PricingRequest confirmed() {
        return PricingRequest.create(Identifiers.newId(), PricingRequest.number(LocalDate.of(2026, 12, 21), 7),
                draft(1, line("SKU-A", 10, List.of(10)), line("SKU-B", 4, List.of(4))), BusinessHours.standard(), 8,
                NOW);
    }

    static PricingRequest.RouteFacts facts(boolean producerActive, boolean producerHasAddress) {
        return new PricingRequest.RouteFacts(true, null,
                Map.of(PRODUCER, new PricingRequest.ProducerFacts(producerActive, producerHasAddress)), List.of());
    }

    static Map<UUID, UUID> allTo(PricingRequest request, UUID producer) {
        Map<UUID, UUID> byLine = new HashMap<>();
        request.lines().forEach(l -> byLine.put(l.id(), producer));
        return byLine;
    }

    static PricingRequest routed() {
        PricingRequest request = confirmed();
        request.lockRoute(Identifiers.newId(), WAREHOUSE, null, allTo(request, PRODUCER), facts(true, true),
                COORDINATOR, BusinessHours.standard(), 8, NOW);
        return request;
    }

    static List<PricingRequest.LineCost> costs(PricingRequest request, long unitCost) {
        return request.lines().stream().map(l -> new PricingRequest.LineCost(l.id(), BigDecimal.valueOf(unitCost)))
                .toList();
    }

    @Test
    void aConfirmedRequestWaitsForItsRouteWithinTheWorkingDay() {
        PricingRequest request = confirmed();

        assertThat(request.requestNumber()).isEqualTo("YCG-20261221-0007");
        assertThat(request.status()).isEqualTo(PricingRequestStatus.AWAITING_ROUTE);
        assertThat(request.revisionNo()).isEqualTo(1);
        assertThat(request.rootId()).isEqualTo(request.id());
        assertThat(request.waitingStep()).contains(PricingRequest.Step.ROUTING);
        assertThat(request.routeDueAt()).isEqualTo(PricingRequest.stepDue(BusinessHours.standard(), NOW, 8));
        assertThat(request.fingerprint()).isNull();
        assertThat(request.lines()).extracting(PricingRequestLine::lineNo).containsExactly(1, 2);
    }

    static PricingRequest.Draft belowMoq(String note) {
        return new PricingRequest.Draft(CUSTOMER, PROJECT, PricingRequestSource.REORDER, null, null, null, null, 1, null,
                List.of(), address(), null, List.of(line("SKU-A", 2, List.of(2))), SALES, note, List.of("SKU-A"));
    }

    @Test
    void aLineBelowItsMoqIsLetThroughOnlyWithANoteSayingWhy() {
        for (String none : new String[] {null, "   "}) {
            assertThatThrownBy(() -> PricingRequest.create(Identifiers.newId(), "YCG-20261221-0002", belowMoq(none),
                    BusinessHours.standard(), 8, NOW))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).errorCode())
                    .isEqualTo(ErrorCode.PRICING_REQUEST_BELOW_MOQ_NOTE_REQUIRED);
        }
        assertThatThrownBy(() -> PricingRequest.create(Identifiers.newId(), "YCG-20261221-0002",
                belowMoq("x".repeat(PricingRequest.MAX_REASON + 1)), BusinessHours.standard(), 8, NOW))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);

        PricingRequest request = PricingRequest.create(Identifiers.newId(), "YCG-20261221-0002",
                belowMoq("  Khach chot gia don nho  "), BusinessHours.standard(), 8, NOW);
        assertThat(request.belowMoqNote()).isEqualTo("Khach chot gia don nho");
        assertThat(confirmed().belowMoqNote()).isNull();
    }

    @Test
    void deliveryDatesAreCheckedNotThrownOn() {
        LocalDate first = LocalDate.of(2027, 1, 10);
        PricingRequest.Draft dated = new PricingRequest.Draft(CUSTOMER, PROJECT, PricingRequestSource.REORDER, null, null,
                null, null, 2, first, List.of(first, first.plusDays(14)), address(), null,
                List.of(line("SKU-A", 10, List.of(5, 5))), SALES);
        PricingRequest request = PricingRequest.create(Identifiers.newId(), "YCG-20261221-0003", dated,
                BusinessHours.standard(), 8, NOW);
        assertThat(request.deliveryDates()).containsExactly(first, first.plusDays(14));

        PricingRequest revision = request.revise(Identifiers.newId(), dated, "khach giu ngay", false,
                BusinessHours.standard(), 8, NOW);
        assertThat(revision.deliveryDates()).containsExactly(first, first.plusDays(14));

        PricingRequest.Draft tooMany = new PricingRequest.Draft(CUSTOMER, PROJECT, PricingRequestSource.REORDER, null,
                null, null, null, 1, first, List.of(first, first.plusDays(14)), address(), null,
                List.of(line("SKU-A", 10, List.of(10))), SALES);
        assertThatThrownBy(() -> PricingRequest.create(Identifiers.newId(), "YCG-20261221-0004", tooMany,
                BusinessHours.standard(), 8, NOW))
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.PRICING_REQUEST_BATCHES_INVALID);
    }

    @Test
    void aSkuTwiceIsRefused() {
        assertThatThrownBy(() -> PricingRequest.create(Identifiers.newId(), "YCG-20261221-0001",
                draft(1, line("SKU-A", 10, List.of(10)), line("SKU-A", 2, List.of(2))), BusinessHours.standard(), 8,
                NOW))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.PRICING_REQUEST_LINES_INVALID);
    }

    @Test
    void aSplitThatDoesNotAddUpIsRefused() {
        assertThatThrownBy(() -> PricingRequest.create(Identifiers.newId(), "YCG-20261221-0001",
                draft(2, line("SKU-A", 10, List.of(6, 3))), BusinessHours.standard(), 8, NOW))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).errorCode())
                .isEqualTo(ErrorCode.PRICING_REQUEST_BATCHES_INVALID);
    }

    @Test
    void lockingTheRouteFingerprintsItAndStartsTheCostingClock() {
        PricingRequest request = routed();

        assertThat(request.status()).isEqualTo(PricingRequestStatus.AWAITING_COST);
        assertThat(request.currentRoute()).hasValueSatisfying(route -> {
            assertThat(route.routeNo()).isEqualTo(1);
            assertThat(route.cause()).isEqualTo(PricingRoute.Cause.INITIAL);
            assertThat(route.warehouseId()).isEqualTo(WAREHOUSE);
        });
        assertThat(request.fingerprint()).hasSize(64);
        assertThat(request.costDueAt()).isEqualTo(PricingRequest.stepDue(BusinessHours.standard(), NOW, 8));
    }

    @Test
    void aLineWithoutAProducerIsRefusedFieldByField() {
        PricingRequest request = confirmed();
        Map<UUID, UUID> byLine = new HashMap<>();
        byLine.put(request.lines().getFirst().id(), PRODUCER);

        assertThatThrownBy(() -> request.lockRoute(Identifiers.newId(), WAREHOUSE, null, byLine, facts(true, true),
                COORDINATOR, BusinessHours.standard(), 8, NOW))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_ROUTE_INCOMPLETE);
                    assertThat(e.fieldErrors()).extracting(f -> f.field()).containsExactly("lines[1].producerId");
                });
    }

    @Test
    void aProducerWithoutAnAddressCannotTakeTheRoute() {
        PricingRequest request = confirmed();

        assertThatThrownBy(() -> request.lockRoute(Identifiers.newId(), WAREHOUSE, null, allTo(request, PRODUCER),
                facts(true, false), COORDINATOR, BusinessHours.standard(), 8, NOW))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_ROUTE_PRODUCER_INVALID);
                    assertThat(e.details()).containsEntry("reason", "NO_ADDRESS");
                });
    }

    @Test
    void aProducerThatDoesNotPrintTheMethodIsRefused() {
        PricingRequest request = confirmed();
        UUID line = request.lines().getFirst().id();
        PricingRequest.RouteFacts facts = new PricingRequest.RouteFacts(true, null,
                Map.of(PRODUCER, new PricingRequest.ProducerFacts(true, true)),
                List.of(new PricingRequest.Unprintable(line, PRODUCER, "FLEXO")));

        assertThatThrownBy(() -> request.lockRoute(Identifiers.newId(), WAREHOUSE, null, allTo(request, PRODUCER),
                facts, COORDINATOR, BusinessHours.standard(), 8, NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_ROUTE_PRODUCER_CANNOT_PRINT));
    }

    @Test
    void costingEveryLineWritesOneSheetPerSkuOnTheCurrentRoute() {
        PricingRequest request = routed();
        UUID route = request.currentRoute().orElseThrow().id();

        List<CostSheet> sheets = request.enterCosts(costs(request, 1_200), LocalDate.of(2027, 3, 31), null,
                Identifiers::newId, ACCOUNTANT, NOW);

        assertThat(request.status()).isEqualTo(PricingRequestStatus.COSTED);
        assertThat(request.costedBy()).isEqualTo(ACCOUNTANT);
        assertThat(sheets).hasSize(2).allSatisfy(sheet -> {
            assertThat(sheet.pricingRequestId()).isEqualTo(request.id());
            assertThat(sheet.pricingRouteId()).isEqualTo(route);
            assertThat(sheet.origin()).isEqualTo(CostSheet.Origin.ENTERED);
            assertThat(sheet.breaks()).singleElement()
                    .satisfies(b -> assertThat(b.minCartons()).isEqualTo(CostSheet.REQUEST_BREAK));
        });
    }

    @Test
    void aLineWithoutACostIsRefused() {
        PricingRequest request = routed();
        List<PricingRequest.LineCost> one = costs(request, 1_200).subList(0, 1);

        assertThatThrownBy(() -> request.enterCosts(one, LocalDate.of(2027, 3, 31), null, Identifiers::newId,
                ACCOUNTANT, NOW))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_COSTS_INCOMPLETE);
                    assertThat(e.fieldErrors()).extracting(f -> f.field()).containsExactly("lines[1].unitCost");
                });
        assertThat(request.status()).isEqualTo(PricingRequestStatus.AWAITING_COST);
    }

    @Test
    void aCostedRouteIsNotCorrectedButChanged() {
        PricingRequest request = routed();
        request.enterCosts(costs(request, 1_200), LocalDate.of(2027, 3, 31), null, Identifiers::newId, ACCOUNTANT, NOW);

        assertThatThrownBy(() -> request.correctRoute(Identifiers.newId(), WAREHOUSE, null, allTo(request, PRODUCER),
                facts(true, true), COORDINATOR, BusinessHours.standard(), 8, NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_ROUTE_ALREADY_COSTED));
    }

    @Test
    void aCorrectionBeforeCostingRestartsTheCostingClock() {
        PricingRequest request = routed();
        Instant later = NOW.plusSeconds(3_600);

        request.correctRoute(Identifiers.newId(), WAREHOUSE, "In ky mau", allTo(request, PRODUCER), facts(true, true),
                COORDINATOR, BusinessHours.standard(), 8, later);

        assertThat(request.routes()).hasSize(2);
        assertThat(request.currentRoute().orElseThrow().cause()).isEqualTo(PricingRoute.Cause.CORRECTION);
        assertThat(request.costDueAt()).isEqualTo(PricingRequest.stepDue(BusinessHours.standard(), later, 8));
    }

    @Test
    void aQuoteIsDrawnOnlyFromACostedRequest() {
        PricingRequest request = routed();

        assertThatThrownBy(() -> request.quoted(NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_REQUEST_NOT_COSTED));

        request.enterCosts(costs(request, 1_200), LocalDate.of(2027, 3, 31), null, Identifiers::newId, ACCOUNTANT, NOW);
        request.quoted(NOW);
        assertThat(request.status()).isEqualTo(PricingRequestStatus.QUOTED);

        request.quoteWithdrawnUnsent();
        assertThat(request.status()).isEqualTo(PricingRequestStatus.COSTED);
        assertThat(request.quotedAt()).isNull();
    }

    @Test
    void returnedFromCostingThenCancelled() {
        PricingRequest request = routed();

        request.returnToSales(PricingRequest.Step.COSTING, "Thieu so mau", ACCOUNTANT, NOW);
        assertThat(request.status()).isEqualTo(PricingRequestStatus.RETURNED);
        assertThat(request.returnedFrom()).isEqualTo(PricingRequest.Step.COSTING);
        assertThat(request.waitingStep()).isEmpty();

        request.cancel("Khach khong dat", SALES, NOW);
        assertThat(request.status()).isEqualTo(PricingRequestStatus.CANCELLED);
        assertThatThrownBy(() -> request.cancel("again", SALES, NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_REQUEST_STATE_INVALID));
    }

    @Test
    void aReturnFromTheWrongStepIsRefused() {
        PricingRequest request = confirmed();

        assertThatThrownBy(() -> request.returnToSales(PricingRequest.Step.COSTING, "x", ACCOUNTANT, NOW))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_REQUEST_STATE_INVALID));
    }

    @Test
    void costsAreReusedOnlyFromARequestWithTheSameFingerprint() {
        PricingRequest earlier = routed();
        List<CostSheet> earlierSheets = earlier.enterCosts(costs(earlier, 1_200), LocalDate.of(2027, 3, 31), null,
                Identifiers::newId, ACCOUNTANT, NOW);

        PricingRequest same = PricingRequest.create(Identifiers.newId(), "YCG-20261221-0008",
                new PricingRequest.Draft(CUSTOMER, PROJECT, PricingRequestSource.REORDER, null, null, null, null, 1, null,
                        List.of(), address(), null, earlier.lines().stream().map(l -> new PricingRequest.LineDraft(
                                Identifiers.newId(), l.customerSkuId(), l.sku(), l.designSnapshotId(), null,
                                l.uomConversionId(), l.unitsPerCarton(), l.cartons(), l.batchCartons(), null))
                        .toList(), SALES), BusinessHours.standard(), 8, NOW);
        same.lockRoute(Identifiers.newId(), WAREHOUSE, null, allTo(same, PRODUCER), facts(true, true), COORDINATOR,
                BusinessHours.standard(), 8, NOW);

        assertThat(same.fingerprint()).isEqualTo(earlier.fingerprint());
        assertThat(same.canReuse(earlier, earlierSheets, LocalDate.of(2026, 12, 21))).isTrue();
        assertThat(same.canReuse(earlier, earlierSheets, LocalDate.of(2027, 4, 1))).isFalse();

        List<CostSheet> reused = same.reuseCosts(earlier, earlierSheets, Identifiers::newId, NOW);
        assertThat(same.status()).isEqualTo(PricingRequestStatus.COSTED);
        assertThat(same.costsReusedFromId()).isEqualTo(earlier.id());
        assertThat(same.costedBy()).isNull();
        assertThat(reused).allSatisfy(sheet -> {
            assertThat(sheet.origin()).isEqualTo(CostSheet.Origin.REUSED);
            assertThat(sheet.pricingRequestId()).isEqualTo(same.id());
        });
    }

    @Test
    void aRevisionSupersedesTheRequestAndKeepsItsNumber() {
        PricingRequest request = routed();

        PricingRequest revision = request.revise(Identifiers.newId(),
                draft(1, line("SKU-A", 12, List.of(12))), "khach doi so thung", false, BusinessHours.standard(), 8,
                NOW);

        assertThat(revision.requestNumber()).isEqualTo(request.requestNumber());
        assertThat(revision.revisionNo()).isEqualTo(2);
        assertThat(revision.rootId()).isEqualTo(request.rootId());
        assertThat(revision.revisionOfId()).isEqualTo(request.id());
        assertThat(revision.status()).isEqualTo(PricingRequestStatus.AWAITING_ROUTE);
        assertThat(request.status()).isEqualTo(PricingRequestStatus.SUPERSEDED);
        assertThat(request.supersededById()).isEqualTo(revision.id());
    }
}
