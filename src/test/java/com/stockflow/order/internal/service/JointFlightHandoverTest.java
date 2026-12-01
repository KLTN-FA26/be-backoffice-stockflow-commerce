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
 * WF-05 redelivery review round 2 N2 / N10 (owner decision 4, read as "no extra trip for the returned goods"): a joint
 * flight - goods that came back riding with the batch in flight - is not forced whole onto one handover. The batch may
 * need several vehicles, and dispatch ties each rider to a vehicle carrying the batch ({@code RidingTogether}); at the
 * order, the flight leaves short only as any flight does: when Sales allowed partial shipments, else
 * {@code ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED}.
 */
class JointFlightHandoverTest {

    private static final UUID BATCH = UUID.randomUUID();

    private static Order packed(boolean partial) {
        Order order = OrderFixtures.released();
        order.decidePartialShipment(partial);
        order.startPicking(STAFF, NOW);
        order.markPacked(NOW, STAFF);
        return order;
    }

    private static ShipmentHandover partOf(Order order) {
        return new ShipmentHandover(UUID.randomUUID(), List.of(new ShipmentHandover.Line(order.lines().get(0).id(),
                10)), NOW, STAFF);
    }

    @Test
    @DisplayName("N10: a joint flight short after a short pick leaves when Sales allowed partial shipments")
    void aJointFlightMayLeaveShortWhenSalesAllowIt() {
        Order order = packed(true);
        BatchInFlight joint = new BatchInFlight(BATCH, 1, null, 0, true);

        assertThat(order.recordHandover(partOf(order), BigDecimal.ZERO, joint, LocalDate.of(2026, 10, 27))).isTrue();
        assertThat(order.unitsDueTogether(joint)).isEqualTo(5);
    }

    @Test
    @DisplayName("N10: otherwise it is refused with the ordinary partial-shipment error")
    void aJointFlightShortWithoutPartialShipmentIsRefused() {
        Order order = packed(false);
        BatchInFlight joint = new BatchInFlight(BATCH, 1, null, 0, true);

        assertThat(codeOf(() -> order.recordHandover(partOf(order), BigDecimal.ZERO, joint, LocalDate.of(2026, 10, 27))))
                .isEqualTo(ErrorCode.ORDER_PARTIAL_SHIPMENT_NOT_ALLOWED);
    }
}
