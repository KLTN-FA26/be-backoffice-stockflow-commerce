package com.stockflow.order.internal.service;

import com.stockflow.common.error.ErrorCode;
import com.stockflow.order.api.ShipmentHandover;
import com.stockflow.order.internal.domain.BatchInFlight;
import com.stockflow.order.internal.domain.Order;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.stockflow.order.internal.service.OrderFixtures.NOW;
import static com.stockflow.order.internal.service.OrderFixtures.STAFF;
import static com.stockflow.order.internal.service.OrderFixtures.codeOf;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * WF-05 redelivery review M4 (owner decision 4; 17 §4.15 step 64 "phải lên cùng một xe"): goods that came back riding
 * with the batch in flight leave with it on one vehicle - a handover of part of that flight is refused
 * ({@code DELIVERY_FAILURE_REDELIVERY_NOT_TOGETHER}) even when Sales allowed partial shipments; the same handover of a
 * flight nothing rides with stays a partial shipment Sales allowed.
 */
class JointFlightHandoverTest {

    private static final UUID BATCH = UUID.randomUUID();

    private static Order packed() {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(true);
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        return order;
    }

    private static ShipmentHandover partOf(Order order) {
        return new ShipmentHandover(UUID.randomUUID(), List.of(new ShipmentHandover.Line(order.lines().get(0).id(),
                10)), NOW, STAFF);
    }

    @Test
    @DisplayName("a joint flight leaves on one vehicle, whatever the partial-shipment setting")
    void aJointFlightIsNotHandedOverInPart() {
        Order order = packed();
        BatchInFlight joint = new BatchInFlight(BATCH, 1, null, 0, true);

        assertThat(codeOf(() -> order.recordHandover(partOf(order), BigDecimal.ZERO, joint, LocalDate.of(2026, 10, 27))))
                .isEqualTo(ErrorCode.DELIVERY_FAILURE_REDELIVERY_NOT_TOGETHER);
    }

    @Test
    @DisplayName("a flight nothing rides with may leave in part when Sales allowed it")
    void anOrdinaryFlightMayLeaveInPart() {
        Order order = packed();
        BatchInFlight alone = new BatchInFlight(BATCH, 1, null, 0);

        assertThat(order.recordHandover(partOf(order), BigDecimal.ZERO, alone, LocalDate.of(2026, 10, 27))).isTrue();
        assertThat(order.unitsDueTogether(alone)).isEqualTo(5);
    }
}
