package com.stockflow.order.internal.domain;

import com.stockflow.common.domain.Money;
import com.stockflow.common.domain.Sku;
import com.stockflow.order.api.CancellationReasonCode;
import com.stockflow.order.api.FeeKind;
import com.stockflow.order.api.ShipmentHandover;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pricing round 2 item 1 (D136, proposed rule "collected = liquidation = invoices"): a carton surcharge goes with its
 * cartons. Closing cartons closes their surcharge with its VAT in the value payment settles, and the order's worth
 * ({@link Order#billable}) keeps the surcharge of the cartons still live only - what the delivery invoices carry.
 */
class CartonSurchargeClosureTest {

    private static final Instant T0 = Instant.parse("2026-11-01T03:00:00Z");
    private static final UUID STAFF = UUID.randomUUID();
    private static final UUID S1 = UUID.randomUUID();

    /** 20 cartons of 50 cups at 2 000 VND, 8 % VAT, a surcharge of 5 000 VND a carton; S1 carries 4 cartons. */
    private static Order fourCartonsHandedOver() {
        OrderLine line = Order.line(new Sku("LY12-ACME-01"), 1000, Money.vnd(2_000), null)
                .withCartons(UUID.randomUUID(), 20, 50)
                .withCartonSurcharge(new CartonSurcharge(new BigDecimal("5000"), "Đóng hai lớp chống ẩm"));
        line.withTax(new BigDecimal("8"));
        Order order = Order.draft(OrderNumber.of(LocalDate.of(2026, 11, 1), 9), UUID.randomUUID(), UUID.randomUUID(),
                List.of(line), T0);
        order.attachFees(List.of(OrderFee.of(UUID.randomUUID(), FeeKind.CARTON_SURCHARGE, new Sku("LY12-ACME-01"),
                Money.vnd(100_000), new BigDecimal("8"))));
        order.lines().forEach(l -> order.attachReservations(l.id(), List.of(UUID.randomUUID())));
        order.decidePartialShipment(true);
        order.sendContract(STAFF, T0);
        order.contractSigned(false, false, STAFF, T0);
        UUID warehouse = UUID.randomUUID();
        order.chooseShippingWarehouse(warehouse, true, STAFF, T0);
        order.release(warehouse, "HCM", STAFF, T0);
        order.startPicking(STAFF, T0);
        order.markPacked(T0, STAFF);
        order.recordHandover(new ShipmentHandover(S1, List.of(new ShipmentHandover.Line(order.lines().get(0).id(),
                200)), T0, STAFF));
        order.pullDomainEvents();
        order.pullTransitions();
        return order;
    }

    @Test
    @DisplayName("untouched, the order is worth its total: every surcharge whole")
    void untouched() {
        Order order = fourCartonsHandedOver();
        assertThat(order.cartonSurchargeLive().amount()).isEqualByComparingTo("108000");
        assertThat(order.billable()).isEqualByComparingTo(order.total().amount());
        assertThat(order.closedAmount()).isEqualByComparingTo("0");
    }

    @Test
    @DisplayName("closing the 16 cartons left closes their goods and their surcharge, both with VAT")
    void closingTheRestClosesItsSurcharge() {
        Order order = fourCartonsHandedOver();
        BigDecimal closed = order.closeRemainder(CancellationReasonCode.CUSTOMER_REQUEST, "Khách không lấy nữa", STAFF,
                T0.plusSeconds(3600));
        // Goods 800 x 2 000 x 1.08 = 1 728 000; surcharge 16 x 5 000 x 1.08 = 86 400.
        assertThat(closed).isEqualByComparingTo("1814400");
        // What stays: 4 cartons - goods 432 000 and surcharge 21 600, what the delivery's invoice carries.
        assertThat(order.cartonSurchargeLive().amount()).isEqualByComparingTo("21600");
        assertThat(order.billable()).isEqualByComparingTo("453600");
        assertThat(order.closedAmount()).isEqualByComparingTo("1814400");
        assertThat(Order.liveCartons(order.lines().getFirst())).isEqualTo(4);
    }
}
