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
}
