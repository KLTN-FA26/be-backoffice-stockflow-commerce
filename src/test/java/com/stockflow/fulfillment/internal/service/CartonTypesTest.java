package com.stockflow.fulfillment.internal.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The cartons of a delivery paper grouped by carton type, and what a column of types adds up to. */
class CartonTypesTest {

    private static CartonTypes.Carton carton(String sku, String lot, int units, String kg, String l, String w,
                                             String h) {
        return new CartonTypes.Carton(sku, lot, units, kg == null ? null : new BigDecimal(kg),
                l == null ? null : new BigDecimal(l), w == null ? null : new BigDecimal(w),
                h == null ? null : new BigDecimal(h));
    }

    @Test
    @DisplayName("cartons of one SKU are one type: its count, pieces, weight and volume are the cartons' sums, the lots "
            + "its cartons' lots in order; types come in SKU order")
    void oneRowPerSku() {
        List<CartonTypes.Carton> cartons = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            cartons.add(carton("LY12", i < 8 ? "PRD-2" : "PRD-1", 1000, "11.5", "48", "38", "58"));
        }
        for (int i = 0; i < 6; i++) {
            cartons.add(carton("HOP20", null, 50, "9.8", "52", "42", "45"));
        }
        List<CartonTypes.Type> types = CartonTypes.group(cartons);

        assertThat(types).extracting(CartonTypes.Type::sku).containsExactly("HOP20", "LY12");
        CartonTypes.Type ly = types.get(1);
        assertThat(ly.cartons()).isEqualTo(12);
        assertThat(ly.units()).isEqualTo(12_000);
        assertThat(ly.kg()).isEqualByComparingTo("138.00");
        assertThat(CartonTypes.m3(ly.m3())).isEqualTo("1,270");
        assertThat(ly.lots()).containsExactly("PRD-1", "PRD-2");
        assertThat(types.get(0).lots()).isEmpty();
        CartonTypes.Totals total = CartonTypes.total(types);
        assertThat(total.cartons()).isEqualTo(18);
        assertThat(total.units()).isEqualTo(12_300);
        assertThat(total.kg()).isEqualByComparingTo("196.80");
        assertThat(CartonTypes.m3(total.m3())).isEqualTo("1,860");
    }

    @Test
    @DisplayName("the rows are rounded once and the total adds the rounded rows, so a printed column always adds up")
    void totalsAddTheRoundedRows() {
        // 3 x 0,105792 = 0,317376 -> 0,317; two such types: 0,634, not 0,635 (the sum of the unrounded).
        List<CartonTypes.Type> types = CartonTypes.group(List.of(
                carton("A", null, 10, "1.004", "48", "38", "58"), carton("A", null, 10, "1.004", "48", "38", "58"),
                carton("A", null, 10, "1.004", "48", "38", "58"),
                carton("B", null, 10, "1.004", "48", "38", "58"), carton("B", null, 10, "1.004", "48", "38", "58"),
                carton("B", null, 10, "1.004", "48", "38", "58")));
        assertThat(types).extracting(t -> CartonTypes.m3(t.m3())).containsExactly("0,317", "0,317");
        assertThat(CartonTypes.m3(CartonTypes.total(types).m3())).isEqualTo("0,634");
        assertThat(types).extracting(t -> CartonTypes.kg(t.kg())).containsExactly("3,01", "3,01");
        assertThat(CartonTypes.kg(CartonTypes.total(types).kg())).isEqualTo("6,02");
    }

    @Test
    @DisplayName("nothing is invented: a carton with no weight or no size gives its row none, and the total none")
    void unknownStaysUnknown() {
        List<CartonTypes.Type> types = CartonTypes.group(List.of(carton("A", null, 10, null, "48", "38", "58"),
                carton("B", null, 10, "2", null, null, null)));
        assertThat(types.get(0).kg()).isNull();
        assertThat(types.get(0).m3()).isNotNull();
        assertThat(types.get(1).m3()).isNull();
        assertThat(types.get(1).size()).isEmpty();
        CartonTypes.Totals total = CartonTypes.total(types);
        assertThat(total.kg()).isNull();
        assertThat(total.m3()).isNull();
        assertThat(total.cartons()).isEqualTo(2);
        assertThat(CartonTypes.kg(null)).isEmpty();
    }

    @Test
    @DisplayName("cartons of one SKU that differ (never in the data: no part cartons) stay two types, not averaged")
    void differingCartonsAreTwoTypes() {
        List<CartonTypes.Type> types = CartonTypes.group(List.of(carton("A", null, 1000, "11.5", "48", "38", "58"),
                carton("A", null, 500, "6", "48", "38", "30")));
        assertThat(types).hasSize(2);
        assertThat(types.get(0).unitsPerCarton()).isEqualTo(1000);
        assertThat(CartonTypes.packed(org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                com.stockflow.common.document.DocumentParts::bundle), types))
                .isEqualTo("1.000 cái/thùng × 1 thùng + 500 cái/thùng × 1 thùng");
    }

    @Test
    @DisplayName("the catalogue names the types; a SKU it does not name prints by its code")
    void names() {
        List<CartonTypes.Type> types = CartonTypes.named(CartonTypes.group(List.of(
                carton("A", null, 1, "1", "1", "1", "1"), carton("B", null, 1, "1", "1", "1", "1"))), Map.of("A", "Ly"));
        assertThat(types).extracting(CartonTypes.Type::label).containsExactly("Ly", "B");
    }
}
