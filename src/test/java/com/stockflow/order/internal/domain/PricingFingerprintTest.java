package com.stockflow.order.internal.domain;

import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** {@link PricingFingerprint}: what makes two requests cost the same (D13), and nothing else. */
class PricingFingerprintTest {

    static final UUID WAREHOUSE = Identifiers.newId();
    static final UUID PRODUCER = Identifiers.newId();
    static final UUID SNAPSHOT_A = Identifiers.newId();
    static final UUID SNAPSHOT_B = Identifiers.newId();
    static final UUID UNIT = Identifiers.newId();

    static PricingRequestLine line(int no, String sku, UUID snapshot, int cartons, List<Integer> split) {
        return new PricingRequestLine(Identifiers.newId(), no, Identifiers.newId(), sku, snapshot, null, UNIT, 50,
                cartons, split, null);
    }

    static String of(List<PricingRequestLine> lines, int batches, PricingDeliveryAddress address, UUID warehouse,
                     UUID producer) {
        Map<UUID, UUID> byLine = new java.util.HashMap<>();
        lines.forEach(l -> byLine.put(l.id(), producer));
        return PricingFingerprint.of(lines, batches, address, warehouse, byLine);
    }

    static List<PricingRequestLine> twoLines() {
        return List.of(line(1, "SKU-A", SNAPSHOT_A, 10, List.of(10)), line(2, "SKU-B", SNAPSHOT_B, 4, List.of(4)));
    }

    @Test
    void theSameDealHasTheSameFingerprintWhateverTheLineOrderOrIds() {
        List<PricingRequestLine> lines = twoLines();
        List<PricingRequestLine> reversed = List.of(line(1, "SKU-B", SNAPSHOT_B, 4, List.of(4)),
                line(2, "SKU-A", SNAPSHOT_A, 10, List.of(10)));

        String first = of(lines, 1, PricingRequestTest.address(), WAREHOUSE, PRODUCER);

        assertThat(first).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(of(reversed, 1, PricingRequestTest.address(), WAREHOUSE, PRODUCER)).isEqualTo(first);
    }

    @Test
    void cartonsWarehouseProducerAndAddressEachChangeIt() {
        String base = of(twoLines(), 1, PricingRequestTest.address(), WAREHOUSE, PRODUCER);

        assertThat(of(List.of(line(1, "SKU-A", SNAPSHOT_A, 11, List.of(11)), line(2, "SKU-B", SNAPSHOT_B, 4,
                List.of(4))), 1, PricingRequestTest.address(), WAREHOUSE, PRODUCER)).isNotEqualTo(base);
        assertThat(of(twoLines(), 1, PricingRequestTest.address(), Identifiers.newId(), PRODUCER)).isNotEqualTo(base);
        assertThat(of(twoLines(), 1, PricingRequestTest.address(), WAREHOUSE, Identifiers.newId())).isNotEqualTo(base);
        PricingDeliveryAddress elsewhere = new PricingDeliveryAddress(null, "Nguyen Van Nhan", "0901234567",
                "1 Le Loi", null, "00004", "Phuong Hang Bac", "01", "Thanh pho Ha Noi", "VN", null, null);
        assertThat(of(twoLines(), 1, elsewhere, WAREHOUSE, PRODUCER)).isNotEqualTo(base);
    }

    @Test
    void theSplitOverBatchesChangesIt() {
        String oneBatch = of(List.of(line(1, "SKU-A", SNAPSHOT_A, 10, List.of(10))), 1, PricingRequestTest.address(),
                WAREHOUSE, PRODUCER);
        String twoBatches = of(List.of(line(1, "SKU-A", SNAPSHOT_A, 10, List.of(6, 4))), 2,
                PricingRequestTest.address(), WAREHOUSE, PRODUCER);

        assertThat(twoBatches).isNotEqualTo(oneBatch);
    }

    @Test
    void aLineWithoutAProducerHasNoFingerprint() {
        List<PricingRequestLine> lines = twoLines();

        assertThatThrownBy(() -> PricingFingerprint.of(lines, 1, PricingRequestTest.address(), WAREHOUSE,
                Map.of(lines.getFirst().id(), PRODUCER))).isInstanceOf(IllegalArgumentException.class);
    }
}
