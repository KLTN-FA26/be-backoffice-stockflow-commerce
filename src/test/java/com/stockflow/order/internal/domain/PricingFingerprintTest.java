package com.stockflow.order.internal.domain;

import com.stockflow.common.id.Identifiers;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link PricingFingerprint}: what makes two requests cost the same (D13), and nothing else - since owner 20/12 the
 * request's own frozen facts only, no warehouse and no producer.
 */
class PricingFingerprintTest {

    static final UUID SNAPSHOT_A = Identifiers.newId();
    static final UUID SNAPSHOT_B = Identifiers.newId();
    static final UUID UNIT = Identifiers.newId();

    static PricingRequestLine line(int no, String sku, UUID snapshot, int cartons, List<Integer> split) {
        return new PricingRequestLine(Identifiers.newId(), no, Identifiers.newId(), sku, snapshot, null, UNIT, 50,
                cartons, split, null);
    }

    static String of(List<PricingRequestLine> lines, int batches, PricingDeliveryAddress address) {
        return PricingFingerprint.of(lines, batches, address);
    }

    static List<PricingRequestLine> twoLines() {
        return List.of(line(1, "SKU-A", SNAPSHOT_A, 10, List.of(10)), line(2, "SKU-B", SNAPSHOT_B, 4, List.of(4)));
    }

    @Test
    void theSameDealHasTheSameFingerprintWhateverTheLineOrderOrIds() {
        List<PricingRequestLine> lines = twoLines();
        List<PricingRequestLine> reversed = List.of(line(1, "SKU-B", SNAPSHOT_B, 4, List.of(4)),
                line(2, "SKU-A", SNAPSHOT_A, 10, List.of(10)));

        String first = of(lines, 1, PricingRequestTest.address());

        assertThat(first).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(of(reversed, 1, PricingRequestTest.address())).isEqualTo(first);
    }

    @Test
    void cartonsAndAddressEachChangeIt() {
        String base = of(twoLines(), 1, PricingRequestTest.address());

        assertThat(of(List.of(line(1, "SKU-A", SNAPSHOT_A, 11, List.of(11)), line(2, "SKU-B", SNAPSHOT_B, 4,
                List.of(4))), 1, PricingRequestTest.address())).isNotEqualTo(base);
        PricingDeliveryAddress elsewhere = new PricingDeliveryAddress(null, "Nguyen Van Nhan", "0901234567",
                "1 Le Loi", null, "00004", "Phuong Hang Bac", "01", "Thanh pho Ha Noi", "VN", null, null);
        assertThat(of(twoLines(), 1, elsewhere)).isNotEqualTo(base);
    }

    @Test
    void theSplitOverBatchesChangesIt() {
        String oneBatch = of(List.of(line(1, "SKU-A", SNAPSHOT_A, 10, List.of(10))), 1, PricingRequestTest.address());
        String twoBatches = of(List.of(line(1, "SKU-A", SNAPSHOT_A, 10, List.of(6, 4))), 2,
                PricingRequestTest.address());

        assertThat(twoBatches).isNotEqualTo(oneBatch);
    }
}
