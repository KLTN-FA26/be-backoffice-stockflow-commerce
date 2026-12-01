package com.stockflow.order.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.DeliveryFailureReason;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * WF-05 review N3: goods that came back are held again by whole cartons only. A case owing a part of a carton is
 * refused when it is opened, and what is still to hold is counted in cartons, never in loose units.
 */
class DeliveryFailureCaseTest {

    private final UUID line = UUID.randomUUID();

    private DeliveryFailureCase caseOf(int units) {
        return DeliveryFailureCase.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                UUID.randomUUID(), "RR-1", UUID.randomUUID(), DeliveryFailureReason.CUSTOMER_ABSENT, null,
                Map.of(line, units), List.of(), Instant.parse("2026-11-12T08:00:00Z"));
    }

    @Test
    void wholeCartonsPassAndALineNotInCartonsCountsByTheUnit() {
        caseOf(4).requireWholeCartons(Map.of(line, 2));
        caseOf(3).requireWholeCartons(Map.of());
    }

    @Test
    void aPartOfACartonIsRefused() {
        assertThatThrownBy(() -> caseOf(3).requireWholeCartons(Map.of(line, 2)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not whole cartons of 2");
        assertThatThrownBy(() -> caseOf(4).requireWholeCartons(Map.of(line, 0)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void whatIsStillToHoldIsCountedInCartons() {
        var failure = caseOf(4);

        assertThat(failure.cartonsToHold(line, 2, 0)).isEqualTo(2);
        assertThat(failure.cartonsToHold(line, 2, 2)).isEqualTo(1);
        assertThat(failure.cartonsToHold(line, 2, 4)).as("held whole").isZero();
        assertThat(failure.cartonsToHold(UUID.randomUUID(), 2, 0)).as("not a line of the case").isZero();
        assertThatThrownBy(() -> failure.cartonsToHold(line, 2, 1)).as("a part of a carton held")
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("still to hold");
        assertThatThrownBy(() -> caseOf(3).cartonsToHold(line, 2, 0))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("came back");
    }

    private static final UUID SALES = UUID.randomUUID();
    private static final Instant DECIDED = Instant.parse("2026-11-15T08:00:00Z");

    @Test
    @DisplayName("r2: Sales' cancellation of an OPEN case records the cause they found; the carrier's reason stays")
    void aSalesCancellationRecordsTheCause() {
        var failure = caseOf(4);

        failure.cancel("Khách từ chối nhận, huỷ phần chưa giao", DeliveryFailureReason.REFUSED, SALES, DECIDED);

        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.decidedCause()).isEqualTo(DeliveryFailureReason.REFUSED);
        assertThat(failure.failureReason()).isEqualTo(DeliveryFailureReason.CUSTOMER_ABSENT);
        assertThat(failure.decidedBy()).isEqualTo(SALES);
    }

    @Test
    @DisplayName("r2: from OPEN the cause is required (VALIDATION_FAILED, field cause), and nothing changes")
    void aCauseIsRequiredFromOpen() {
        var failure = caseOf(4);

        assertThatThrownBy(() -> failure.cancel("huỷ", null, SALES, DECIDED))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                    assertThat(e.fieldErrors()).extracting(com.stockflow.common.api.FieldError::field)
                            .containsExactly("cause");
                });
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.OPEN);
    }

    @Test
    @DisplayName("r2: the system's carrier-path closure records no cause; a closed case is not decided again")
    void theSystemClosureRecordsNone() {
        var failure = caseOf(4);

        failure.cancel("Closed when the shipment came back", SALES, DECIDED);

        assertThat(failure.decidedCause()).isNull();
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThatThrownBy(() -> failure.cancel("again", DeliveryFailureReason.OTHER, SALES, DECIDED))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.errorCode())
                        .isEqualTo(ErrorCode.DELIVERY_FAILURE_INVALID_TRANSITION));
    }

    // ---- redelivery reviews: a case from the carrier's report, goods held, termination basis

    private DeliveryFailureCase atReport(int units) {
        return DeliveryFailureCase.openAtReport(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                UUID.randomUUID(), DeliveryFailureReason.REFUSED, null, Map.of(line, units),
                Instant.parse("2026-11-10T08:00:00Z"));
    }

    @Test
    @DisplayName("17 §4.15 step 62/63: opened at the report without a receipt; the receipt is attached once, its moment "
            + "the start of the answer period; the reason follows the shipment only until then")
    void aCaseOpenedAtTheReportTakesItsReceiptOnce() {
        var failure = atReport(4);
        assertThat(failure.awaitingReceipt()).isTrue();
        assertThat(failure.goodsBackAt()).isNull();
        failure.followShipmentReason(DeliveryFailureReason.WRONG_ADDRESS, "sai số nhà");
        UUID warehouse = UUID.randomUUID();

        failure.attachReceipt(UUID.randomUUID(), "RR-7", warehouse, Instant.parse("2026-11-12T08:00:00Z"));

        assertThat(failure.awaitingReceipt()).isFalse();
        assertThat(failure.goodsBackAt()).isEqualTo(Instant.parse("2026-11-12T08:00:00Z"));
        assertThat(failure.warehouseId()).as("where the goods came back to").isEqualTo(warehouse);
        assertThat(failure.failureReason()).isEqualTo(DeliveryFailureReason.WRONG_ADDRESS);
        assertThatThrownBy(() -> failure.attachReceipt(UUID.randomUUID(), "RR-8", warehouse, DECIDED))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> failure.followShipmentReason(DeliveryFailureReason.REFUSED, null))
                .as("fixed from the receipt on").isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("review item 9: a termination records its basis; a case terminated before the receipt still takes it")
    void aTerminationRecordsItsBasis() {
        var failure = atReport(4);

        failure.cancel("Chấm dứt theo thông báo", DeliveryFailureReason.REFUSED,
                DeliveryFailureCase.TerminationBasis.NOTICE, SALES, DECIDED);
        failure.attachReceipt(UUID.randomUUID(), "RR-7", UUID.randomUUID(), DECIDED.plusSeconds(3600));

        assertThat(failure.terminationBasis()).isEqualTo(DeliveryFailureCase.TerminationBasis.NOTICE);
        assertThat(failure.status()).isEqualTo(DeliveryFailureCase.Status.CANCELLED);
        assertThat(failure.awaitingReceipt()).isFalse();
    }

    @Test
    @DisplayName("review stock M2: an OPEN case wants held only what came back into stock - never a carton recorded "
            + "NOT_STOCKED, nor goods still on their way")
    void anOpenCaseWantsOnlyWhatCameBackIntoStock() {
        var onItsWay = atReport(4);
        assertThat(onItsWay.unitsWanted(line, "CUP", java.util.Set.of("LPN-1"))).isZero();

        var back = DeliveryFailureCase.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null,
                UUID.randomUUID(), "RR-1", UUID.randomUUID(), DeliveryFailureReason.CUSTOMER_ABSENT, null,
                Map.of(line, 6), List.of(new DeliveryFailureCase.Carton("LPN-1", "CUP", "L1", 2, null),
                        new DeliveryFailureCase.Carton("LPN-2", "CUP", "L1", 2, "NOT_STOCKED: rách"),
                        new DeliveryFailureCase.Carton("LPN-3", "LID", "L1", 2, null)),
                Instant.parse("2026-11-12T08:00:00Z"));

        assertThat(back.unitsWanted(line, "CUP", java.util.Set.of("LPN-1", "LPN-2"))).as("LPN-1 only")
                .isEqualTo(2);
        // Review stock S3: a carton still in quarantine, not put away, is not held for yet.
        assertThat(back.unitsWanted(line, "CUP", java.util.Set.of())).as("LPN-1 in quarantine").isZero();
    }

    @Test
    @DisplayName("review stock M3: what is still to hold is whole cartons, rounded down - never an exception that would "
            + "stop every other order's top-up")
    void wholeCartonsToHoldNeverThrows() {
        assertThat(DeliveryFailureCase.wholeCartonsToHold(5, 2, 0)).isEqualTo(2);
        assertThat(DeliveryFailureCase.wholeCartonsToHold(5, 2, 1)).isEqualTo(2);
        assertThat(DeliveryFailureCase.wholeCartonsToHold(4, 2, 4)).isZero();
        assertThat(DeliveryFailureCase.wholeCartonsToHold(2, 2, 6)).as("more held than wanted").isZero();
        assertThat(caseOf(3).inWholeCartons(Map.of(line, 2))).isFalse();
        assertThat(caseOf(4).inWholeCartons(Map.of(line, 2))).isTrue();
    }

}
