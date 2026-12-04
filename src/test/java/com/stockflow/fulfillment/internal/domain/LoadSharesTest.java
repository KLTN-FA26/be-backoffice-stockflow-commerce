package com.stockflow.fulfillment.internal.domain;

import com.stockflow.fulfillment.internal.domain.LoadShares.Cartons;
import com.stockflow.fulfillment.internal.domain.LoadShares.Share;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** How a dispatched vehicle is shared out among the orders on it (VC-15; HOP-DONG-API §1.12). */
class LoadSharesTest {

    private static final UUID ORDER_1 = UUID.randomUUID();
    private static final UUID ORDER_2 = UUID.randomUUID();
    private static final UUID LINE_A = UUID.randomUUID();
    private static final UUID LINE_B = UUID.randomUUID();
    private static final UUID LINE_C = UUID.randomUUID();

    @Test
    @DisplayName("By volume: five 96,000 cm³ cartons against one of 48,000 take 10/11 of the truck")
    void byVolume() {
        List<Share> shares = LoadShares.of(List.of(
                new Cartons(ORDER_1, LINE_A, 3, 3, BigDecimal.valueOf(288_000)),
                new Cartons(ORDER_1, LINE_B, 2, 2, BigDecimal.valueOf(192_000)),
                new Cartons(ORDER_2, LINE_C, 1, 1, BigDecimal.valueOf(48_000))));

        assertThat(shares).extracting(Share::orderId).containsExactly(ORDER_1, ORDER_2);
        assertThat(shares.get(0).share().doubleValue()).isCloseTo(10.0 / 11, within(1e-12));
        assertThat(shares.get(1).share().doubleValue()).isCloseTo(1.0 / 11, within(1e-12));
        assertThat(shares.get(0).share().add(shares.get(1).share()))
                .as("unrounded: whole to 34 digits").isCloseTo(BigDecimal.ONE, within(new BigDecimal("1e-30")));
        assertThat(shares).noneMatch(Share::byCount);
        assertThat(shares.get(0).cartonsByOrderLine()).isEqualTo(Map.of(LINE_A, 3, LINE_B, 2));
    }

    @Test
    @DisplayName("One carton of the load without a size: the whole load is shared by count")
    void byCountWhenACartonHasNoSize() {
        List<Share> shares = LoadShares.of(List.of(
                new Cartons(ORDER_1, LINE_A, 3, 3, BigDecimal.valueOf(288_000)),
                new Cartons(ORDER_2, LINE_C, 1, 0, BigDecimal.ZERO)));

        assertThat(shares).allMatch(Share::byCount);
        assertThat(shares.get(0).share()).isEqualByComparingTo("0.75");
        assertThat(shares.get(1).share()).isEqualByComparingTo("0.25");
    }

    @Test
    @DisplayName("A parcel naming no line takes room but belongs to no line")
    void parcelWithoutLine() {
        List<Share> shares = LoadShares.of(List.of(
                new Cartons(ORDER_1, null, 1, 1, BigDecimal.valueOf(50_000)),
                new Cartons(ORDER_1, LINE_A, 1, 1, BigDecimal.valueOf(50_000)),
                new Cartons(ORDER_2, LINE_C, 2, 2, BigDecimal.valueOf(100_000))));

        assertThat(shares.get(0).share()).isEqualByComparingTo("0.5");
        assertThat(shares.get(0).cartonsByOrderLine()).isEqualTo(Map.of(LINE_A, 1));
        assertThat(LoadShares.of(List.of())).isEmpty();
    }
}
