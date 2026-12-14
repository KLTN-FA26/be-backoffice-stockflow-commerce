package com.stockflow.procurement.internal.domain;

import com.stockflow.fulfillment.api.ShippedCarton;
import com.stockflow.fulfillment.api.ShippedCartons;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P7a (plan-giao D5; kltn-docs 03 §4.2, 09 §5): what a shipment's return receipt takes back - every carton of a failed
 * shipment, only the refused cartons of a delivery with exceptions - and that each carton of it says why it came back,
 * as {@code check_return_receipt_carton} says again.
 */
class ReturnReceiptRefusedCartonTest {

    private static final Instant NOW = Instant.parse("2026-12-12T03:00:00Z");
    private static final UUID CLERK = UUID.randomUUID();
    private static final UUID QC = UUID.randomUUID();
    private static final List<ShippedCarton> CARTONS = List.of(
            new ShippedCarton("LPN-0001", "CUP-12OZ", "LOT-1", 24),
            new ShippedCarton("lpn-0002", "CUP-12OZ", "LOT-1", 24),
            new ShippedCarton("LPN-0003", "CUP-12OZ", "LOT-1", 24));

    private static ShippedCartons shipment(String status, Set<String> refused) {
        return new ShippedCartons(UUID.randomUUID(), "SO-1-S1", UUID.randomUUID(), UUID.randomUUID(), status, null,
                CARTONS, refused);
    }

    private static ReturnReceipt.Carton carton(UUID pkg) {
        return new ReturnReceipt.Carton(UUID.randomUUID(), pkg, "LPN-0002", "CUP-12OZ", "LOT-1", 24, null, CLERK, NOW,
                24, CLERK);
    }

    @Test
    @DisplayName("a failed shipment comes back whole, as a failed shipment's")
    void failedShipmentComesBackWhole() {
        ShippedCartons failed = shipment("DELIVERY_FAILED", Set.of());

        assertThat(failed.receivable()).isTrue();
        assertThat(failed.comingBack()).hasSize(3);
        assertThat(failed.cartonSource()).isEqualTo(ShippedCartons.SOURCE_FAILED_SHIPMENT);
        assertThat(shipment("RETURNED", Set.of()).receivable()).as("a later trip of goods received back").isTrue();
    }

    @Test
    @DisplayName("a delivery with exceptions sends back its refused cartons only; one with none refused is not a return")
    void deliveryWithExceptionsSendsBackItsRefusedCartons() {
        ShippedCartons exceptions = shipment("DELIVERED_WITH_EXCEPTIONS", Set.of("LPN-0002"));

        assertThat(exceptions.receivable()).isTrue();
        assertThat(exceptions.comingBack()).extracting(ShippedCarton::lpn)
                .as("matched whatever the case of the label").containsExactly("lpn-0002");
        assertThat(exceptions.cartons()).as("a return request still sees every carton delivered").hasSize(3);
        assertThat(exceptions.cartonSource()).isEqualTo(ShippedCartons.SOURCE_REFUSED_CARTON);
        assertThat(shipment("DELIVERED_WITH_EXCEPTIONS", Set.of()).receivable())
                .as("only missing cartons, or the refusals corrected away").isFalse();
        assertThat(shipment("DELIVERED", Set.of()).receivable()).isFalse();
        assertThat(shipment("HANDED_OVER", Set.of()).receivable()).isFalse();
    }

    @Test
    @DisplayName("a shipment's carton says why it comes back; a return request's says nothing")
    void aShipmentsCartonNamesItsSource() {
        ReturnReceipt ofShipment = ReturnReceipt.forShipment(UUID.randomUUID(), "GR-RET-7", UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), QC, CLERK, null, NOW);
        UUID pkg = UUID.randomUUID();

        assertThatThrownBy(() -> ofShipment.scan(carton(pkg))).isInstanceOf(IllegalArgumentException.class);
        assertThat(ofShipment.scan(carton(pkg).from(ReturnReceipt.Carton.REFUSED_CARTON)).source())
                .isEqualTo(ReturnReceipt.Carton.REFUSED_CARTON);
        assertThatThrownBy(() -> ofShipment.quarantine(pkg, null))
                .as("everything goes into the receipt's quarantine area: no per-carton choice")
                .isInstanceOf(com.stockflow.common.error.BusinessException.class);

        ReturnReceipt ofRequest = ReturnReceipt.forReturnRequest(UUID.randomUUID(), "GR-RET-6", UUID.randomUUID(),
                UUID.randomUUID(), UUID.randomUUID(), QC, CLERK, null, NOW);
        assertThatThrownBy(() -> ofRequest.scan(carton(pkg).from(ReturnReceipt.Carton.FAILED_SHIPMENT)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(ofRequest.scan(carton(pkg)).source()).isNull();
        assertThatThrownBy(() -> carton(pkg).from("CUSTOMER_OTHER")).isInstanceOf(IllegalArgumentException.class);
    }
}
