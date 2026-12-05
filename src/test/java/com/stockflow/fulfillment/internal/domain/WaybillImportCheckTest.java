package com.stockflow.fulfillment.internal.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Each line of a vehicle import checked against its load (kltn-docs 09 §4.4 step 2, BR-25, E18; 04/12/2026: a line is a
 * booking - load code, plate, driver, phone, agreed price): the reason a line is refused, and NEW / OVERWRITE / SAME for
 * one that applies.
 */
class WaybillImportCheckTest {

    private static WaybillImportCheck.LoadFacts load(String code, LoadStatus status, String plate, String driver,
                                                     String phone, String price) {
        return new WaybillImportCheck.LoadFacts(UUID.randomUUID(), code, status, plate, driver, phone,
                price == null ? null : new BigDecimal(price), plate == null ? null : "SFC-HCM-261204-001-0", true, true);
    }

    private static WaybillImportCheck.LoadFacts planned(String code) {
        return load(code, LoadStatus.PLANNED, null, null, null, null);
    }

    private static WaybillImportFile.Row row(int line, String code) {
        return new WaybillImportFile.Row(line, code, "51C-1", "An", "0900", "1500000");
    }

    private static List<String> results(List<WaybillImportCheck.Verdict> verdicts) {
        return verdicts.stream().map(v -> v.row().line() + ":" + (v.problem() == null ? v.outcome() : v.problem()))
                .toList();
    }

    @Test
    @DisplayName("a line applies as NEW (a planned vehicle is booked), OVERWRITE (\"sẽ ghi đè\": a booked vehicle's details "
            + "change) or SAME (nothing changes)")
    void applying() {
        Map<String, WaybillImportCheck.LoadFacts> loads = Map.of(
                "LD-1", planned("LD-1"),
                "LD-2", load("LD-2", LoadStatus.VEHICLE_BOOKED, "51C-OLD", "An", "0900", "1500000"),
                "LD-3", load("LD-3", LoadStatus.VEHICLE_BOOKED, "51C-1", "An", "0900", "1500000"));

        List<WaybillImportCheck.Verdict> verdicts = WaybillImportCheck.check(
                List.of(row(2, "LD-1"), row(3, "LD-2"), row(4, "LD-3")), loads, null);

        assertThat(results(verdicts)).containsExactly("2:NEW", "3:OVERWRITE", "4:SAME");
        assertThat(verdicts).allMatch(WaybillImportCheck.Verdict::applies);
        assertThat(verdicts.get(0).price()).isEqualByComparingTo("1500000");
        // On the import an overwrite applies only when the dispatcher confirmed it after the preview (BR-25).
        assertThat(results(WaybillImportCheck.check(List.of(row(3, "LD-2")), loads, Set.of())))
                .containsExactly("3:OVERWRITE_NOT_CONFIRMED");
        assertThat(results(WaybillImportCheck.check(List.of(row(3, "LD-2")), loads, Set.of(3))))
                .containsExactly("3:OVERWRITE");
    }

    @Test
    @DisplayName("every reason a line is refused, each line on its own")
    void refusals() {
        WaybillImportCheck.LoadFacts outside = new WaybillImportCheck.LoadFacts(UUID.randomUUID(), "LD-X",
                LoadStatus.PLANNED, null, null, null, null, null, true, false);
        WaybillImportCheck.LoadFacts unconfirmed = new WaybillImportCheck.LoadFacts(UUID.randomUUID(), "LD-U",
                LoadStatus.PLANNED, null, null, null, null, null, false, true);
        Map<String, WaybillImportCheck.LoadFacts> loads = Map.of(
                "LD-P", planned("LD-P"),
                "LD-C", load("LD-C", LoadStatus.CANCELLED, "51C-1", "An", "0900", "1"),
                "LD-D", load("LD-D", LoadStatus.DISPATCHED, "51C-1", "An", "0900", "1"),
                "LD-L", load("LD-L", LoadStatus.LOADING, "51C-1", "An", "0900", "1"),
                "LD-R", planned("LD-R"),
                "LD-U", unconfirmed,
                "LD-X", outside);

        List<WaybillImportCheck.Verdict> verdicts = WaybillImportCheck.check(List.of(
                new WaybillImportFile.Row(2, null, "51C-1", "An", "0900", "1500000"),
                new WaybillImportFile.Row(3, "LD-P", null, "An", "0900", "1500000"),
                new WaybillImportFile.Row(4, "LD-P", "51C-1", "An", "0900", null),
                new WaybillImportFile.Row(5, "LD-P", "5".repeat(21), "An", "0900", "1500000"),
                new WaybillImportFile.Row(6, "LD-P", "51C-1", "An", "0900", "1.5"),
                new WaybillImportFile.Row(7, "LD-P", "51C-1", "An", "0900", "-5"),
                row(8, "LD-NO"),
                row(9, "LD-X"),
                row(10, "LD-R"), row(11, "LD-R"),
                row(12, "LD-C"), row(13, "LD-D"), row(14, "LD-L"), row(15, "LD-U")), loads, null);

        assertThat(results(verdicts)).containsExactly("2:MISSING_FIELDS", "3:MISSING_FIELDS", "4:MISSING_FIELDS",
                "5:INVALID_VEHICLE_DETAILS", "6:INVALID_PRICE", "7:INVALID_PRICE", "8:LOAD_NOT_FOUND",
                "9:LOAD_OUT_OF_SCOPE", "10:LOAD_REPEATED", "11:LOAD_REPEATED", "12:LOAD_CANCELLED", "13:LOAD_LEFT",
                "14:LOAD_LOADING", "15:PLAN_NOT_CONFIRMED");
        // A load of another warehouse is never named in a verdict.
        assertThat(verdicts.get(7).load()).isNull();
    }

    @Test
    @DisplayName("the price is whole VND, with or without thousands separators; nothing else")
    void prices() {
        assertThat(WaybillImportCheck.price("1500000")).isEqualByComparingTo("1500000");
        assertThat(WaybillImportCheck.price(" 1.500.000 ")).isEqualByComparingTo("1500000");
        assertThat(WaybillImportCheck.price("1,500,000")).isEqualByComparingTo("1500000");
        assertThat(WaybillImportCheck.price("0")).isEqualByComparingTo("0");
        assertThat(WaybillImportCheck.price("1.5")).isNull();
        assertThat(WaybillImportCheck.price("15,00")).isNull();
        assertThat(WaybillImportCheck.price("abc")).isNull();
        assertThat(WaybillImportCheck.price("-1")).isNull();
        assertThat(WaybillImportCheck.price(null)).isNull();
    }

    @Test
    @DisplayName("a line refused for something else neither refuses a good line nor counts as a repeat")
    void repeatsCountOnlyGoodLines() {
        Map<String, WaybillImportCheck.LoadFacts> loads = Map.of("LD-1", planned("LD-1"));

        List<WaybillImportCheck.Verdict> verdicts = WaybillImportCheck.check(List.of(
                new WaybillImportFile.Row(2, "LD-1", "51C-1", "An", "0900", "x"), row(3, "LD-1")), loads, null);

        assertThat(results(verdicts)).containsExactly("2:INVALID_PRICE", "3:NEW");
    }
}
