package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.BusinessHours;
import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link PricingRequest}: the deal's pricing request from Sales' confirmation through the coordinator's feasibility
 * confirmation (owner 20/12) and costing (quote rework 18/12). The database states the same rules again; {@code tools/db/qa/99_pricing_request*.sql} checks that side.
 */
class PricingRequestTest {

    static final Instant NOW = Instant.parse("2026-12-21T02:00:00Z"); // a Monday, 09:00 in Vietnam
    static final UUID CUSTOMER = Identifiers.newId();
    static final UUID PROJECT = Identifiers.newId();
    static final UUID SALES = Identifiers.newId();
    static final UUID COORDINATOR = Identifiers.newId();
    static final UUID ACCOUNTANT = Identifiers.newId();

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

    /** {@link #confirmed()} confirmed feasible by the coordinator: AWAITING_COST. */
    static PricingRequest feasible() {
        PricingRequest request = confirmed();
        request.confirmFeasibility(null, List.of(), COORDINATOR, BusinessHours.standard(), 8, NOW);
        return request;
    }

    static List<PricingRequest.LineCost> costs(PricingRequest request, long unitCost) {
        return request.lines().stream().map(l -> new PricingRequest.LineCost(l.id(), BigDecimal.valueOf(unitCost)))
                .toList();
    }

    @Test
    void aConfirmedRequestWaitsForTheCoordinatorWithinTheWorkingDay() {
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
    void confirmingFeasibilityFingerprintsItAndStartsTheCostingClock() {
        PricingRequest request = confirmed();

        request.confirmFeasibility("  Xuong kip lich giao  ", List.of(), COORDINATOR, BusinessHours.standard(), 8, NOW);

        assertThat(request.status()).isEqualTo(PricingRequestStatus.AWAITING_COST);
        assertThat(request.feasibilityConfirmedAt()).isEqualTo(NOW);
        assertThat(request.feasibilityConfirmedBy()).isEqualTo(COORDINATOR);
        assertThat(request.feasibilityNote()).isEqualTo("Xuong kip lich giao");
        assertThat(request.fingerprint()).hasSize(64)
                .isEqualTo(PricingFingerprint.of(request.lines(), request.batchCount(), request.address()));
        assertThat(request.costDueAt()).isEqualTo(PricingRequest.stepDue(BusinessHours.standard(), NOW, 8));
        assertThat(request.waitingStep()).contains(PricingRequest.Step.COSTING);

        assertThatThrownBy(() -> request.confirmFeasibility(null, List.of(), COORDINATOR, BusinessHours.standard(), 8,
                NOW)).isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_REQUEST_STATE_INVALID));
    }

    @Test
    void aBlankNoteIsNoNoteAndALongOneIsRefused() {
        PricingRequest blank = confirmed();
        blank.confirmFeasibility("   ", List.of(), COORDINATOR, BusinessHours.standard(), 8, NOW);
        assertThat(blank.feasibilityNote()).isNull();

        PricingRequest request = confirmed();
        assertThatThrownBy(() -> request.confirmFeasibility("x".repeat(1001), List.of(), COORDINATOR,
                BusinessHours.standard(), 8, NOW))
                .extracting(e -> ((BusinessException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThat(request.status()).isEqualTo(PricingRequestStatus.AWAITING_ROUTE);
    }

    @Test
    void aLineNoActiveWarehousePrintsBlocksTheConfirmationNamingIt() {
        PricingRequest request = confirmed();
        PricingRequestLine second = request.lines().get(1);

        assertThatThrownBy(() -> request.confirmFeasibility(null,
                List.of(new PricingRequest.Unprintable(second.id(), "FLEXO")), COORDINATOR, BusinessHours.standard(), 8,
                NOW))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.PRICING_REQUEST_NO_WAREHOUSE);
                    assertThat(e.details().get("lines")).isEqualTo(List.of(Map.of("lineId", second.id().toString(),
                            "lineNo", 2, "sku", "SKU-B", "methodCode", "FLEXO")));
                });
        assertThat(request.status()).isEqualTo(PricingRequestStatus.AWAITING_ROUTE);
        assertThat(request.fingerprint()).isNull();
        assertThat(request.feasibilityConfirmedAt()).isNull();

        // The coordinator then returns it to Sales, as any request that cannot be delivered.
        request.returnToSales(PricingRequest.Step.ROUTING, "Khong xuong nao in flexo", COORDINATOR, NOW);
        assertThat(request.status()).isEqualTo(PricingRequestStatus.RETURNED);
    }

    @Test
    void costingEveryLineWritesOneSheetPerSku() {
        PricingRequest request = feasible();

        List<CostSheet> sheets = request.enterCosts(costs(request, 1_200), LocalDate.of(2027, 3, 31), null,
                Identifiers::newId, ACCOUNTANT, NOW);

        assertThat(request.status()).isEqualTo(PricingRequestStatus.COSTED);
        assertThat(request.costedBy()).isEqualTo(ACCOUNTANT);
        assertThat(sheets).hasSize(2).allSatisfy(sheet -> {
            assertThat(sheet.pricingRequestId()).isEqualTo(request.id());
            assertThat(sheet.origin()).isEqualTo(CostSheet.Origin.ENTERED);
            assertThat(sheet.breaks()).singleElement()
                    .satisfies(b -> assertThat(b.minCartons()).isEqualTo(CostSheet.REQUEST_BREAK));
        });
    }

    @Test
    void aLineWithoutACostIsRefused() {
        PricingRequest request = feasible();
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
    void aQuoteIsDrawnOnlyFromACostedRequest() {
        PricingRequest request = feasible();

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
        PricingRequest request = feasible();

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
        PricingRequest earlier = feasible();
        List<CostSheet> earlierSheets = earlier.enterCosts(costs(earlier, 1_200), LocalDate.of(2027, 3, 31), null,
                Identifiers::newId, ACCOUNTANT, NOW);

        PricingRequest same = PricingRequest.create(Identifiers.newId(), "YCG-20261221-0008",
                new PricingRequest.Draft(CUSTOMER, PROJECT, PricingRequestSource.REORDER, null, null, null, null, 1, null,
                        List.of(), address(), null, earlier.lines().stream().map(l -> new PricingRequest.LineDraft(
                                Identifiers.newId(), l.customerSkuId(), l.sku(), l.designSnapshotId(), null,
                                l.uomConversionId(), l.unitsPerCarton(), l.cartons(), l.batchCartons(), null))
                        .toList(), SALES), BusinessHours.standard(), 8, NOW);
        same.confirmFeasibility(null, List.of(), COORDINATOR, BusinessHours.standard(), 8, NOW);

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
        PricingRequest request = feasible();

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
