package com.stockflow.fulfillment.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.fulfillment.internal.domain.CartonCheck.Carton;
import com.stockflow.fulfillment.internal.domain.CartonCheck.Completion;
import com.stockflow.fulfillment.internal.domain.CartonCheck.PickedCarton;
import com.stockflow.fulfillment.internal.domain.CartonCheck.RemovalReason;
import com.stockflow.fulfillment.internal.domain.CartonCheck.Spec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The carton check session (team plan 4C-6; kltn-docs 08 §4-§5, BR-01...BR-11): both state machines - the session's and
 * the carton's - and each guard in the order the document states it.
 */
class CartonCheckTest {

    private static final Instant NOW = Instant.parse("2026-11-13T08:00:00Z");
    private static final UUID WORKER = UUID.randomUUID();
    private static final UUID OTHER = UUID.randomUUID();
    private static final UUID MANAGER = UUID.randomUUID();
    private static final UUID LINE_A = UUID.randomUUID();
    private static final UUID LINE_B = UUID.randomUUID();
    private static final Spec SPEC = new Spec(new BigDecimal("60"), new BigDecimal("40"), new BigDecimal("40"),
            new BigDecimal("12.5"), true);
    private static final int DIVISOR = 6000;


    private PickedCarton picked(String lpn, UUID orderLine, String sku, int units) {
        return new PickedCarton(UUID.randomUUID(), lpn, orderLine, sku, "LOT1", units);
    }

    private CartonCheck session(PackStatus status, int lastNo) {
        return new CartonCheck(UUID.randomUUID(), "SO-1", status, null, null, null, null, List.of(), lastNo);
    }

    private CartonCheck pending() {
        return session(PackStatus.PENDING, 0);
    }

    /** Started by WORKER, with cartons A1 and A2 (SKU-A, 10 each, line A) and B1 (SKU-B, 5, line B), all TO_CHECK. */
    private CartonCheck started() {
        CartonCheck check = pending();
        check.start(WORKER, false, NOW);
        check.receive(List.of(picked("LPN-A1", LINE_A, "SKU-A", 10), picked("LPN-A2", LINE_A, "SKU-A", 10),
                picked("LPN-B1", LINE_B, "SKU-B", 5)), UUID::randomUUID);
        return check;
    }

    /** The spec of every carton these tests label, by LPN: each is measured as the carton it was received in. */
    private static Map<String, Spec> specs() {
        Map<String, Spec> specs = new LinkedHashMap<>();
        for (String lpn : List.of("LPN-1", "LPN-A1", "LPN-A2", "LPN-A3", "LPN-A9", "LPN-B1", "LPN-B9", "LPN-ELSEWHERE", "LPN-NOPE", "LPN-X1", "LPN-X2")) {
            specs.put(lpn, SPEC);
        }
        return specs;
    }

    private static Map<UUID, Integer> wanted(int a, int b) {
        Map<UUID, Integer> wanted = new LinkedHashMap<>();
        wanted.put(LINE_A, a);
        wanted.put(LINE_B, b);
        return wanted;
    }

    private static Map<UUID, String> skus() {
        return Map.of(LINE_A, "SKU-A", LINE_B, "SKU-B");
    }

    private static void assertCode(Runnable call, ErrorCode code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(code));
    }

    private static void scanLabels(CartonCheck check) {
        check.cartons().stream().filter(c -> c.status() == PackageStatus.CHECKED && c.labelVersion() > 0)
                .forEach(c -> check.verifyLabel(c.lpn(), c.labelBarcode(), WORKER, NOW));
    }

    /** The labels' second scan as before, then the set printed: what "Đã kiểm thùng" asks of the cartons (XUAT3-KT). */
    private static void scanAndPrint(CartonCheck check) {
        scanLabels(check);
        check.printSet(WORKER, NOW);
    }

    private void labelAll(CartonCheck check) {
        check.check("LPN-A1", WORKER, NOW);
        check.check("LPN-A2", WORKER, NOW);
        check.check("LPN-B1", WORKER, NOW);
        check.label(null, specs(), DIVISOR, WORKER, NOW);
        scanLabels(check);
        // The second scan: each label against its own carton (owner decisions LC-KHOP-0212, LC-Q1).
        check.cartons().stream().filter(c -> c.status() == PackageStatus.CHECKED)
                .forEach(c -> check.verifyLabel(c.lpn(), c.labelBarcode(), WORKER, NOW));
        // XUAT3-KT: the labels and the set are printed, which is what "Đã kiểm thùng" asks of the cartons.
        check.printSet(WORKER, NOW);
    }

    @Nested
    @DisplayName("receive: the picked cartons become TO_CHECK cartons")
    class Receive {

        @Test
        @DisplayName("numbers continue the order's highest, label code is <order>-C<n>, LPN upper-cased")
        void numbering() {
            CartonCheck check = session(PackStatus.PENDING, 3);
            List<Carton> added = check.receive(List.of(picked("lpn-x1", LINE_A, "SKU-A", 4),
                    picked("LPN-X2", LINE_A, "SKU-A", 4)), UUID::randomUUID);
            assertThat(added).extracting(Carton::packageNo).containsExactly(4, 5);
            assertThat(added).extracting(Carton::labelCode).containsExactly("SO-1-C4", "SO-1-C5");
            assertThat(added).extracting(Carton::lpn).containsExactly("LPN-X1", "LPN-X2");
            assertThat(added).extracting(Carton::status).containsOnly(PackageStatus.TO_CHECK);
            assertThat(check.changedCartons()).hasSize(2);
        }

        @Test
        @DisplayName("again with the same pick lines adds nothing (idempotent)")
        void idempotent() {
            CartonCheck check = pending();
            PickedCarton one = picked("LPN-1", LINE_A, "SKU-A", 4);
            assertThat(check.receive(List.of(one), UUID::randomUUID)).hasSize(1);
            assertThat(check.receive(List.of(one), UUID::randomUUID)).isEmpty();
            assertThat(check.cartons()).hasSize(1);
        }

        @Test
        @DisplayName("a COMPLETED or CANCELLED session receives nothing")
        void closedSessionsReceiveNothing() {
            assertThat(session(PackStatus.COMPLETED, 0).receive(List.of(picked("LPN-1", LINE_A, "SKU-A", 1)),
                    UUID::randomUUID)).isEmpty();
            assertThat(session(PackStatus.CANCELLED, 0).receive(List.of(picked("LPN-1", LINE_A, "SKU-A", 1)),
                    UUID::randomUUID)).isEmpty();
        }

        @Test
        @DisplayName("a carton holds at least one unit")
        void emptyCarton() {
            assertThatThrownBy(() -> picked("LPN-1", LINE_A, "SKU-A", 0)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("session state machine: PENDING -> IN_PROGRESS -> COMPLETED, or CANCELLED (08 §5.1)")
    class SessionStates {

        @Test
        @DisplayName("start: PENDING becomes IN_PROGRESS with who started it and when")
        void start() {
            CartonCheck check = pending();
            assertThat(check.start(WORKER, false, NOW)).isTrue();
            assertThat(check.status()).isEqualTo(PackStatus.IN_PROGRESS);
            assertThat(check.startedBy()).isEqualTo(WORKER);
            assertThat(check.startedAt()).isEqualTo(NOW);
            assertThat(check.sessionChanged()).isTrue();
        }

        @Test
        @DisplayName("reassign (08 BR-12): the new worker holds the session, the old one is PACKING_TAKEN; cartons, status "
                + "and start time stay")
        void reassign() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            check.saved();

            assertThat(check.reassign(OTHER)).isEqualTo(WORKER);

            assertThat(check.startedBy()).isEqualTo(OTHER);
            assertThat(check.status()).isEqualTo(PackStatus.IN_PROGRESS);
            assertThat(check.startedAt()).isEqualTo(NOW);
            assertThat(check.sessionChanged()).isTrue();
            assertThat(check.carton("LPN-A1").orElseThrow().status()).isEqualTo(PackageStatus.CHECKED);
            check.requireWorkable(OTHER, false);
            assertCode(() -> check.requireWorkable(WORKER, false), ErrorCode.PACKING_TAKEN);
            check.requireWorkable(WORKER, true);
        }

        @Test
        @DisplayName("reassign needs a session in progress and a different worker: PACK_STATE_CONFLICT otherwise")
        void reassignRefusals() {
            assertCode(() -> pending().reassign(OTHER), ErrorCode.PACK_STATE_CONFLICT);
            assertCode(() -> started().reassign(WORKER), ErrorCode.PACK_STATE_CONFLICT);
            assertCode(() -> session(PackStatus.COMPLETED, 0).reassign(OTHER), ErrorCode.PACK_STATE_CONFLICT);
            assertCode(() -> session(PackStatus.CANCELLED, 0).reassign(OTHER), ErrorCode.PACK_STATE_CONFLICT);
        }

        @Test
        @DisplayName("start again by the owner or a manager is answered as it is; anyone else gets PACKING_TAKEN")
        void startAgain() {
            CartonCheck check = pending();
            check.start(WORKER, false, NOW);
            check.saved();
            assertThat(check.start(WORKER, false, NOW.plusSeconds(5))).isFalse();
            assertThat(check.start(MANAGER, true, NOW.plusSeconds(5))).isFalse();
            assertThat(check.startedBy()).isEqualTo(WORKER);
            assertThat(check.sessionChanged()).isFalse();
            assertCode(() -> check.start(OTHER, false, NOW), ErrorCode.PACKING_TAKEN);
        }

        @Test
        @DisplayName("a cancelled session cannot be started: PACK_STATE_CONFLICT")
        void startCancelled() {
            assertCode(() -> session(PackStatus.CANCELLED, 0).start(WORKER, false, NOW), ErrorCode.PACK_STATE_CONFLICT);
        }

        @Test
        @DisplayName("requireWorkable: PENDING, COMPLETED and CANCELLED sessions are not worked; the owner and a manager are")
        void workable() {
            assertCode(() -> pending().requireWorkable(WORKER, false), ErrorCode.PACK_STATE_CONFLICT);
            assertCode(() -> session(PackStatus.COMPLETED, 0).requireWorkable(WORKER, false),
                    ErrorCode.PACK_STATE_CONFLICT);
            assertCode(() -> session(PackStatus.CANCELLED, 0).requireWorkable(WORKER, true),
                    ErrorCode.PACK_STATE_CONFLICT);
            CartonCheck check = started();
            check.requireWorkable(WORKER, false);
            check.requireWorkable(MANAGER, true);
            assertCode(() -> check.requireWorkable(OTHER, false), ErrorCode.PACKING_TAKEN);
        }

        @Test
        @DisplayName("requireScannable: a station scan on a COMPLETED session is PACKING_SESSION_COMPLETED (loading verifies a "
                + "reprinted label); the other states answer as requireWorkable")
        void scannable() {
            assertCode(() -> session(PackStatus.COMPLETED, 0).requireScannable(WORKER, false),
                    ErrorCode.PACKING_SESSION_COMPLETED);
            assertCode(() -> pending().requireScannable(WORKER, false), ErrorCode.PACK_STATE_CONFLICT);
            assertCode(() -> session(PackStatus.CANCELLED, 0).requireScannable(WORKER, true),
                    ErrorCode.PACK_STATE_CONFLICT);
            started().requireScannable(WORKER, false);
        }

        @Test
        @DisplayName("completed in full: COMPLETED with who and when; a partial completion leaves it IN_PROGRESS")
        void shipInFullAndInPart() {
            CartonCheck full = started();
            labelAll(full);
            Completion all = full.complete(false, null, false, wanted(20, 5), skus());
            full.ship(all, UUID.randomUUID(), WORKER, NOW.plusSeconds(60));
            assertThat(full.status()).isEqualTo(PackStatus.COMPLETED);
            assertThat(full.completedBy()).isEqualTo(WORKER);
            assertThat(full.completedAt()).isEqualTo(NOW.plusSeconds(60));

            CartonCheck part = started();
            labelAll(part);
            Completion some = part.complete(true, "rest later", true, wanted(30, 5), skus());
            assertThat(some.partial()).isTrue();
            part.ship(some, UUID.randomUUID(), WORKER, NOW);
            assertThat(part.status()).isEqualTo(PackStatus.IN_PROGRESS);
            assertThat(part.completedAt()).isNull();
        }

        @Test
        @DisplayName("a COMPLETED session cannot be completed again, and is not started anew")
        void completedStays() {
            CartonCheck check = session(PackStatus.COMPLETED, 0);
            assertThat(check.start(WORKER, false, NOW)).isFalse();
            assertCode(() -> check.complete(false, null, false, Map.of(), Map.of()), ErrorCode.PACK_STATE_CONFLICT);
        }
    }

    @Nested
    @DisplayName("check: scanning an LPN (08 §4.2 step 3, BR-05)")
    class Check {

        @Test
        @DisplayName("TO_CHECK becomes CHECKED with who and when")
        void scan() {
            CartonCheck check = started();
            CartonCheck.Scan scan = check.check("LPN-A1", WORKER, NOW);
            assertThat(scan.repeated()).isFalse();
            assertThat(scan.carton().status()).isEqualTo(PackageStatus.CHECKED);
            assertThat(scan.carton().checkedBy()).isEqualTo(WORKER);
            assertThat(scan.carton().checkedAt()).isEqualTo(NOW);
        }

        @Test
        @DisplayName("a repeat changes nothing; lower case and spaces are tolerated")
        void repeat() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            check.saved();
            CartonCheck.Scan again = check.check("  lpn-a1 ", OTHER, NOW.plusSeconds(9));
            assertThat(again.repeated()).isTrue();
            assertThat(again.carton().checkedBy()).isEqualTo(WORKER);
            assertThat(again.carton().checkedAt()).isEqualTo(NOW);
            assertThat(check.changedCartons()).isEmpty();
        }

        @Test
        @DisplayName("a carton of no pick line of this task: CARTON_NOT_IN_TASK, and nothing is written")
        void unknownLpn() {
            CartonCheck check = started();
            check.saved();
            assertCode(() -> check.check("LPN-ELSEWHERE", WORKER, NOW), ErrorCode.CARTON_NOT_IN_TASK);
            assertCode(() -> check.check(null, WORKER, NOW), ErrorCode.CARTON_NOT_IN_TASK);
            assertThat(check.changedCartons()).isEmpty();
        }

        @Test
        @DisplayName("a removed carton is not scanned: PACK_STATE_CONFLICT")
        void removed() {
            CartonCheck check = started();
            check.remove("LPN-A1", null, WORKER, NOW);
            assertCode(() -> check.check("LPN-A1", WORKER, NOW), ErrorCode.PACK_STATE_CONFLICT);
        }

        @Test
        @DisplayName("a LABELED carton scanned again is a repeat")
        void labeledRepeat() {
            CartonCheck check = started();
            labelAll(check);
            assertThat(check.check("LPN-A1", WORKER, NOW).repeated()).isTrue();
            assertThat(check.carton("LPN-A1").orElseThrow().status()).isEqualTo(PackageStatus.LABELED);
        }
    }

    @Nested
    @DisplayName("label: BR-07 carton spec, BR-08 only a checked carton, BR-09 volumetric weight")
    class Label {

        @Test
        @DisplayName("with no LPN named, every CHECKED carton is labelled: spec size, full weight, version 1")
        void labelsAllChecked() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            check.check("LPN-B1", WORKER, NOW);
            List<Carton> issued = check.label(null, specs(), DIVISOR, MANAGER, NOW.plusSeconds(3));
            assertThat(issued).as("every carton without a label, scanned or not").extracting(Carton::lpn)
                    .containsExactlyInAnyOrder("LPN-A1", "LPN-A2", "LPN-B1");
            Carton a1 = check.carton("LPN-A1").orElseThrow();
            assertThat(a1.status()).as("issuing a label does not change the status").isEqualTo(PackageStatus.CHECKED);
            assertThat(a1.labelVersion()).isEqualTo(1);
            assertThat(a1.labelBarcode()).isEqualTo(a1.labelCode() + "-V1");
            assertThat(a1.labelVerified()).isFalse();
            assertThat(a1.labeledBy()).isEqualTo(MANAGER);
            assertThat(a1.labeledAt()).isEqualTo(NOW.plusSeconds(3));
            assertThat(a1.lengthCm()).isEqualByComparingTo("60");
            assertThat(a1.weightKg()).isEqualByComparingTo("12.5");
            assertThat(a1.rotatable()).isTrue();
            assertThat(check.carton("LPN-A2").orElseThrow().status()).isEqualTo(PackageStatus.TO_CHECK);
            assertThat(check.printsMade()).hasSize(3).allSatisfy(print -> {
                assertThat(print.kind()).isEqualTo(CartonCheck.PrintKind.FIRST);
                assertThat(print.labelVersion()).isEqualTo(1);
            });
        }

        @Test
        @DisplayName("volumetric weight = L x W x H / divisor, three decimals (60x40x40 / 6000 = 16.000)")
        void dimensionalWeight() {
            CartonCheck check = started();
            labelAll(check);
            assertThat(check.carton("LPN-A1").orElseThrow().dimWeightKg()).isEqualByComparingTo("16.000");
        }

        @Test
        @DisplayName("a tiny carton never rounds to nothing: floor 0.001")
        void dimensionalWeightFloor() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            Spec tiny = new Spec(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, new BigDecimal("0.1"), false);
            check.label(List.of("LPN-A1"), Map.of("LPN-A1", tiny), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            Carton carton = check.carton("LPN-A1").orElseThrow();
            assertThat(carton.dimWeightKg()).isEqualByComparingTo("0.001");
            assertThat(carton.rotatable()).isFalse();
        }

        @Test
        @DisplayName("naming a TO_CHECK carton issues its label too: the label is issued before the LPN is scanned")
        void toCheckLabelled() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            assertThat(check.label(List.of("LPN-A1", "LPN-A2"), specs(), DIVISOR, WORKER, NOW)).hasSize(2);
            assertThat(check.carton("LPN-A2").orElseThrow().status()).isEqualTo(PackageStatus.TO_CHECK);
            assertThat(check.carton("LPN-A2").orElseThrow().labelVersion()).isEqualTo(1);
        }

        @Test
        @DisplayName("asking again labels nothing more and is not an error; a removed carton named is refused")
        void retryAndRemoved() {
            CartonCheck check = started();
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            assertThat(check.label(null, specs(), DIVISOR, WORKER, NOW)).isEmpty();
            assertThat(check.label(List.of(), specs(), DIVISOR, WORKER, NOW)).isEmpty();
            CartonCheck other = started();
            other.remove("LPN-B1", null, WORKER, NOW);
            assertCode(() -> other.label(List.of("LPN-B1"), specs(), DIVISOR, WORKER, NOW), ErrorCode.PACK_STATE_CONFLICT);
        }

        @Test
        @DisplayName("a carton without a spec, or an unmeasured one, stops every label and names every such SKU (BR-07)")
        void unmeasured() {
            CartonCheck check = started();
            labelNothing(check);
            Spec noWeight = new Spec(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, null, true);
            assertThatThrownBy(() -> check.label(null, Map.of("LPN-A1", noWeight, "LPN-A2", noWeight), DIVISOR, WORKER, NOW))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.CARTON_SPEC_UNMEASURED);
                        assertThat(e.getMessage()).contains("SKU-A").contains("SKU-B");
                    });
            assertThat(check.cartons()).extracting(Carton::status).containsOnly(PackageStatus.CHECKED);
            assertThat(check.cartons()).extracting(Carton::labelVersion).containsOnly(0);
        }

        private void labelNothing(CartonCheck check) {
            check.check("LPN-A1", WORKER, NOW);
            check.check("LPN-A2", WORKER, NOW);
            check.check("LPN-B1", WORKER, NOW);
        }

        @Test
        @DisplayName("a zero measure is no measure")
        void zeroMeasure() {
            assertThat(new Spec(BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, true).measured())
                    .isFalse();
            assertThat(new Spec(BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, true).measured())
                    .isTrue();
        }

        @Test
        @DisplayName("naming a LABELED carton again is left as it is: version stays 1, nothing changes")
        void repeatOnLabeled() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            check.label(List.of("LPN-A1"), specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            check.saved();
            assertThat(check.label(List.of("LPN-A1"), specs(), DIVISOR, WORKER, NOW)).isEmpty();
            assertThat(check.carton("LPN-A1").orElseThrow().labelVersion()).isEqualTo(1);
            assertThat(check.changedCartons()).isEmpty();
        }

        @Test
        @DisplayName("'label every CHECKED one' again once all are labelled is a retry: nothing changes and no error, so the "
                + "worker is not told the labels failed (review L2); with nothing labelled at all it is still CARTON_NOT_CHECKED")
        void retryOfLabelAll() {
            CartonCheck check = started();
            labelAll(check);
            check.saved();
            assertThat(check.label(null, specs(), DIVISOR, OTHER, NOW.plusSeconds(30))).isEmpty();
            assertThat(check.label(List.of(), specs(), DIVISOR, OTHER, NOW.plusSeconds(30))).isEmpty();
            assertThat(check.changedCartons()).isEmpty();
            assertThat(check.cartons()).extracting(Carton::labelVersion).containsOnly(1);
            assertThat(check.cartons()).extracting(Carton::labeledBy).containsOnly(WORKER);

            CartonCheck mixed = started();
            mixed.check("LPN-A1", WORKER, NOW);
            mixed.label(null, specs(), DIVISOR, WORKER, NOW);
            scanLabels(mixed);
            assertThat(mixed.label(null, specs(), DIVISOR, WORKER, NOW)).as("A2 and B1 are still TO_CHECK").isEmpty();
            assertThat(mixed.carton("LPN-A2").orElseThrow().status()).isEqualTo(PackageStatus.TO_CHECK);
        }

        @Test
        @DisplayName("a removed carton is not labelled")
        void removedRefused() {
            CartonCheck check = started();
            check.remove("LPN-A1", null, WORKER, NOW);
            assertCode(() -> check.label(List.of("LPN-A1"), specs(), DIVISOR, WORKER, NOW),
                    ErrorCode.PACK_STATE_CONFLICT);
        }

        @Test
        @DisplayName("a carton of another task: CARTON_NOT_IN_TASK")
        void unknownCarton() {
            assertCode(() -> started().label(List.of("LPN-OTHER"), specs(), DIVISOR, WORKER, NOW),
                    ErrorCode.CARTON_NOT_IN_TASK);
        }
    }

    @Nested
    @DisplayName("reprint: the label version goes up (08 BR-08)")
    class Reprint {

        @Test
        @DisplayName("version +1 each time; the measures follow the spec now while the carton is in no shipment")
        void reprint() {
            CartonCheck check = started();
            labelAll(check);
            Spec corrected = new Spec(new BigDecimal("30"), new BigDecimal("30"), new BigDecimal("30"),
                    new BigDecimal("9"), false);
            Carton carton = check.reprint("LPN-A1", corrected, DIVISOR, false, null);
            assertThat(carton.labelVersion()).isEqualTo(2);
            assertThat(carton.lengthCm()).isEqualByComparingTo("30");
            assertThat(carton.weightKg()).isEqualByComparingTo("9");
            assertThat(carton.dimWeightKg()).isEqualByComparingTo("4.500");
            assertThat(carton.rotatable()).isFalse();
            assertThat(check.reprint("LPN-A1", null, DIVISOR, false, null).labelVersion()).isEqualTo(3);
        }

        @Test
        @DisplayName("a carton already in a shipment that waits for dispatch takes the corrected spec when its label is "
                + "printed again: its vehicle is planned later (08 edge case, review M2)")
        void shippedNotPlannedTakesTheCorrectedSpec() {
            CartonCheck check = started();
            labelAll(check);
            Completion all = check.complete(false, null, false, wanted(20, 5), skus());
            check.ship(all, UUID.randomUUID(), WORKER, NOW);
            Spec corrected = new Spec(new BigDecimal("70"), new BigDecimal("40"), new BigDecimal("40"),
                    new BigDecimal("14"), true);
            Carton carton = check.reprint("LPN-A1", corrected, DIVISOR, false, null);
            assertThat(carton.labelVersion()).isEqualTo(2);
            assertThat(carton.lengthCm()).isEqualByComparingTo("70");
            assertThat(carton.weightKg()).isEqualByComparingTo("14");
            assertThat(carton.dimWeightKg()).isEqualByComparingTo("18.667");
            assertThat(carton.shipmentId()).isNotNull();
        }

        @Test
        @DisplayName("a carton a load plan or a vehicle holds keeps the measures its layout was computed from")
        void plannedKeepsMeasures() {
            CartonCheck check = started();
            labelAll(check);
            Completion all = check.complete(false, null, false, wanted(20, 5), skus());
            check.ship(all, UUID.randomUUID(), WORKER, NOW);
            Spec corrected = new Spec(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true);
            Carton carton = check.reprint("LPN-A1", corrected, DIVISOR, true, null);
            assertThat(carton.labelVersion()).isEqualTo(2);
            assertThat(carton.lengthCm()).isEqualByComparingTo("60");
            assertThat(carton.dimWeightKg()).isEqualByComparingTo("16.000");
        }

        @Test
        @DisplayName("the volumetric weight is one rule for the label and for planning: L x W x H / divisor, three decimals, "
                + "never below 0.001; a divisor that is not positive is refused")
        void specDimWeight() {
            assertThat(SPEC.dimWeightKg(DIVISOR)).isEqualByComparingTo("16.000");
            assertThat(new Spec(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, true).dimWeightKg(DIVISOR))
                    .isEqualByComparingTo("0.001");
            assertThatThrownBy(() -> SPEC.dimWeightKg(0)).isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("an unmeasured spec keeps the measures the carton has")
        void unmeasuredSpecKeeps() {
            CartonCheck check = started();
            labelAll(check);
            Carton carton = check.reprint("LPN-A1", new Spec(null, null, null, null, true), DIVISOR, false, null);
            assertThat(carton.lengthCm()).isEqualByComparingTo("60");
            assertThat(carton.labelVersion()).isEqualTo(2);
        }

        @Test
        @DisplayName("fromVersion makes a reprint retry-safe: once the carton is past the version the caller saw, the call "
                + "changes nothing (review L1); null always prints a new version")
        void retryByFromVersion() {
            CartonCheck check = started();
            labelAll(check);
            assertThat(check.reprint("LPN-A1", SPEC, DIVISOR, false, 1).labelVersion()).isEqualTo(2);
            check.saved();
            Carton again = check.reprint("LPN-A1", new Spec(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
                    BigDecimal.ONE, true), DIVISOR, false, 1);
            assertThat(again.labelVersion()).isEqualTo(2);
            assertThat(again.lengthCm()).as("a retry does not re-measure either").isEqualByComparingTo("60");
            assertThat(check.changedCartons()).isEmpty();
            assertThat(check.reprint("LPN-A1", SPEC, DIVISOR, false, 2).labelVersion()).isEqualTo(3);
            assertThat(check.reprint("LPN-A1", SPEC, DIVISOR, false, null).labelVersion()).isEqualTo(4);
            assertThat(check.reprint("LPN-A1", SPEC, DIVISOR, false, 3).labelVersion()).as("an older label seen: done already")
                    .isEqualTo(4);
        }

        @Test
        @DisplayName("who may reprint (08 BR-06): the starter or a manager, IN_PROGRESS and COMPLETED alike; nobody while "
                + "PENDING or once CANCELLED (review L7)")
        void whoMayReprint() {
            CartonCheck working = started();
            working.requireReprintable(WORKER, false);
            working.requireReprintable(MANAGER, true);
            assertCode(() -> working.requireReprintable(OTHER, false), ErrorCode.PACKING_TAKEN);

            CartonCheck done = started();
            labelAll(done);
            done.ship(done.complete(false, null, false, wanted(20, 5), skus()), UUID.randomUUID(), WORKER, NOW);
            assertThat(done.status()).isEqualTo(PackStatus.COMPLETED);
            done.requireReprintable(WORKER, false);
            done.requireReprintable(MANAGER, true);
            assertCode(() -> done.requireReprintable(OTHER, false), ErrorCode.PACKING_TAKEN);

            assertCode(() -> pending().requireReprintable(WORKER, true), ErrorCode.PACK_STATE_CONFLICT);
            CartonCheck cancelled = started();
            cancelled.cancel(NOW, java.util.Set.of());
            assertCode(() -> cancelled.requireReprintable(WORKER, true), ErrorCode.PACK_STATE_CONFLICT);
        }

        @Test
        @DisplayName("TO_CHECK, CHECKED and REMOVED cartons have no label to print again")
        void notLabeled() {
            CartonCheck check = started();
            check.check("LPN-A2", WORKER, NOW);
            check.remove("LPN-B1", null, WORKER, NOW);
            assertCode(() -> check.reprint("LPN-A1", SPEC, DIVISOR, false, null), ErrorCode.LABEL_NOT_PRINTED);
            assertCode(() -> check.reprint("LPN-A2", SPEC, DIVISOR, false, null), ErrorCode.LABEL_NOT_PRINTED);
            assertCode(() -> check.reprint("LPN-B1", SPEC, DIVISOR, false, null), ErrorCode.PACK_STATE_CONFLICT);
            assertCode(() -> check.reprint("LPN-NOPE", SPEC, DIVISOR, false, null), ErrorCode.CARTON_NOT_IN_TASK);
        }
    }

    @Nested
    @DisplayName("remove: REMOVED from TO_CHECK, CHECKED or an unshipped LABELED carton (08 §5.2)")
    class Remove {

        @Test
        @DisplayName("from TO_CHECK, CHECKED and LABELED; the reason is DAMAGED with who, when and the note")
        void fromEachState() {
            CartonCheck check = started();
            check.check("LPN-A2", WORKER, NOW);
            check.check("LPN-B1", WORKER, NOW);
            check.label(List.of("LPN-B1"), specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            for (String lpn : List.of("LPN-A1", "LPN-A2", "LPN-B1")) {
                Carton removed = check.remove(lpn, "  dented corner ", MANAGER, NOW.plusSeconds(7));
                assertThat(removed.status()).isEqualTo(PackageStatus.REMOVED);
                assertThat(removed.removalReason()).isEqualTo(RemovalReason.DAMAGED);
                assertThat(removed.removedBy()).isEqualTo(MANAGER);
                assertThat(removed.removedAt()).isEqualTo(NOW.plusSeconds(7));
                assertThat(removed.removalNote()).isEqualTo("dented corner");
            }
        }

        @Test
        @DisplayName("a blank note is stored as none")
        void blankNote() {
            assertThat(started().remove("LPN-A1", "   ", WORKER, NOW).removalNote()).isNull();
        }

        @Test
        @DisplayName("a repeat is answered as it is and writes nothing")
        void repeat() {
            CartonCheck check = started();
            check.remove("LPN-A1", "first", WORKER, NOW);
            check.saved();
            Carton again = check.remove("LPN-A1", "second", OTHER, NOW.plusSeconds(5));
            assertThat(again.removalNote()).isEqualTo("first");
            assertThat(again.removedBy()).isEqualTo(WORKER);
            assertThat(check.changedCartons()).isEmpty();
        }

        @Test
        @DisplayName("a carton in a shipment: PACKAGE_SHIPPED")
        void shipped() {
            CartonCheck check = started();
            labelAll(check);
            Completion all = check.complete(false, null, false, wanted(20, 5), skus());
            check.ship(all, UUID.randomUUID(), WORKER, NOW);
            assertCode(() -> check.remove("LPN-A1", null, WORKER, NOW), ErrorCode.PACKAGE_SHIPPED);
        }

        @Test
        @DisplayName("another task's carton: CARTON_NOT_IN_TASK")
        void unknown() {
            assertCode(() -> started().remove("LPN-NOPE", null, WORKER, NOW), ErrorCode.CARTON_NOT_IN_TASK);
        }
    }

    @Nested
    @DisplayName("printSet: the session's labels printed as one set (XUAT3-KT)")
    class PrintSetRules {

        @Test
        @DisplayName("every carton not removed and in no shipment is printed at its current label version, by who printed "
                + "it and when; the set is on record with how many; nothing else changes")
        void printsTheCartons() {
            CartonCheck check = started();
            check.remove("LPN-B1", "dented", WORKER, NOW);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            check.saved();
            assertThat(check.lastPrintSet()).isNull();

            Instant at = NOW.plusSeconds(30);
            List<Carton> printed = check.printSet(OTHER, at);

            assertThat(printed).extracting(Carton::lpn).containsExactly("LPN-A1", "LPN-A2");
            assertThat(printed).allSatisfy(c -> {
                assertThat(c.labelPrintedVersion()).isEqualTo(1);
                assertThat(c.labelPrintedAt()).isEqualTo(at);
                assertThat(c.labelPrintedBy()).isEqualTo(OTHER);
                assertThat(c.labelPrinted()).isTrue();
                assertThat(c.status()).as("printing checks nothing").isEqualTo(PackageStatus.TO_CHECK);
            });
            assertThat(check.carton("LPN-B1").orElseThrow().labelPrintedVersion()).isNull();
            assertThat(check.printSetMade()).isEqualTo(new CartonCheck.PrintSet(at, OTHER, 2));
            assertThat(check.lastPrintSet()).isEqualTo(check.printSetMade());
            assertThat(check.changedCartons()).extracting(Carton::lpn).containsExactlyInAnyOrder("LPN-A1", "LPN-A2");
            assertThat(check.sessionChanged()).isFalse();
            check.saved();
            assertThat(check.printSetMade()).as("written once").isNull();
            assertThat(check.lastPrintSet()).isNotNull();
        }

        @Test
        @DisplayName("printed again it is another print: a carton received since is included, one printed again is "
                + "printed at its new version, and a shipped carton is left out")
        void printedAgain() {
            CartonCheck check = started();
            labelAll(check);
            UUID shipment = UUID.randomUUID();
            Completion first = check.complete(true, "rest later", true, wanted(30, 5), skus());
            check.ship(first, shipment, WORKER, NOW);
            check.receive(List.of(picked("LPN-A3", LINE_A, "SKU-A", 10)), UUID::randomUUID);
            check.label(null, specs(), DIVISOR, WORKER, NOW);

            assertThat(check.printSet(WORKER, NOW.plusSeconds(5))).extracting(Carton::lpn).containsExactly("LPN-A3");
            assertThat(check.printSetMade().cartonCount()).isEqualTo(1);

            check.reprint("LPN-A3", CartonCheck.ReprintReason.TORN, SPEC, DIVISOR, false, null, WORKER, NOW);
            assertThat(check.carton("LPN-A3").orElseThrow().labelPrinted()).isFalse();
            assertThat(check.printSet(WORKER, NOW.plusSeconds(9))).extracting(Carton::labelVersion).containsExactly(2);
            assertThat(check.carton("LPN-A3").orElseThrow().labelPrintedVersion()).isEqualTo(2);
        }

        @Test
        @DisplayName("printed again after \"Đã kiểm thùng\": the cartons of the shipment waiting at dispatch, at the "
                + "label version they have - none goes up, none is voided; once handed over, every carton again")
        void printedAgainAfterTheCheckUntilHandover() {
            CartonCheck check = started();
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            check.printSet(WORKER, NOW);
            UUID shipment = UUID.randomUUID();
            check.ship(check.complete(false, null, false, wanted(20, 5), skus()), shipment, WORKER, NOW);
            assertThat(check.status()).isEqualTo(PackStatus.COMPLETED);
            check.saved();

            Instant later = NOW.plusSeconds(600);
            List<Carton> printed = check.printSet(OTHER, later, Set.of(shipment));

            assertThat(printed).extracting(Carton::lpn).containsExactly("LPN-A1", "LPN-A2", "LPN-B1");
            assertThat(printed).allSatisfy(c -> {
                assertThat(c.labelVersion()).as("no new version").isEqualTo(1);
                assertThat(c.labelPrintedVersion()).isEqualTo(1);
                assertThat(c.labelPrintedAt()).isEqualTo(later);
                assertThat(c.status()).isEqualTo(PackageStatus.LABELED);
            });
            assertThat(check.printsMade()).as("no label history row: nothing was reissued").isEmpty();
            assertThat(check.printSets()).extracting(CartonCheck.PrintSet::printedAt).containsExactly(NOW, later);
            assertThat(check.printSetStale()).isFalse();
            assertThat(check.currentPrintSet().printedAt()).as("the same set, printed again").isEqualTo(NOW);
            // Handed over (no shipment waiting any more): the set still prints, every carton again, a copy of what left
            Instant after = later.plusSeconds(600);
            assertThat(check.printSet(OTHER, after, Set.of())).extracting(Carton::labelVersion).containsOnly(1);
            assertThat(check.printSets()).hasSize(3);
        }

        @Test
        @DisplayName("stale: never printed is not stale; printed again is the same set; a label printed again to a new "
                + "version, a carton removed or a carton received since makes it stale until it is printed again")
        void staleness() {
            CartonCheck check = started();
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            assertThat(check.printSetStale()).isFalse();
            assertThat(check.currentPrintSet()).isNull();

            Instant t1 = NOW.plusSeconds(10);
            check.printSet(WORKER, t1);
            check.printSet(OTHER, t1.plusSeconds(5));
            assertThat(check.printSetStale()).isFalse();
            assertThat(check.currentPrintSet()).isEqualTo(new CartonCheck.PrintSet(t1, WORKER, 3));

            // A label printed again (V2), and that label printed on its own: still stale, the set predates it.
            Instant t2 = t1.plusSeconds(60);
            check.reprint("LPN-A1", CartonCheck.ReprintReason.TORN, SPEC, DIVISOR, false, null, WORKER, t2);
            check.markPrinted(List.of(check.carton("LPN-A1").orElseThrow()), WORKER, t2);
            assertThat(check.printSetStale()).isTrue();
            assertThat(check.currentPrintSet()).isNull();
            assertCode(() -> check.complete(false, null, false, wanted(20, 5), skus()), ErrorCode.PACK_PRINT_SET_STALE);

            Instant t3 = t2.plusSeconds(60);
            check.printSet(WORKER, t3);
            assertThat(check.printSetStale()).isFalse();
            assertThat(check.currentPrintSet().printedAt()).as("made again").isEqualTo(t3);
            assertThat(check.carton("LPN-A1").orElseThrow().labelVersion()).isEqualTo(2);

            // A carton removed since.
            check.remove("LPN-B1", "dented", WORKER, t3.plusSeconds(1));
            assertThat(check.printSetStale()).isTrue();
            check.printSet(WORKER, t3.plusSeconds(2));
            assertThat(check.printSetStale()).isFalse();

            // A carton received since: stale with no label, and still once it has one.
            check.receive(List.of(picked("LPN-A3", LINE_A, "SKU-A", 10)), UUID::randomUUID);
            assertThat(check.printSetStale()).isTrue();
            check.label(List.of("LPN-A3"), specs(), DIVISOR, WORKER, t3.plusSeconds(3));
            check.markPrinted(List.of(check.carton("LPN-A3").orElseThrow()), WORKER, t3.plusSeconds(3));
            assertThat(check.printSetStale()).isTrue();
            check.printSet(WORKER, t3.plusSeconds(4));
            assertThat(check.printSetStale()).isFalse();
            assertThat(check.printSets()).hasSize(5);
        }

        @Test
        @DisplayName("stale as read back: the issue time of each carton's current label version against the latest print")
        void staleAsStored() {
            UUID id = UUID.randomUUID();
            Carton carton = new Carton(id, 1, "SO-1-C1", picked("LPN-A1", LINE_A, "SKU-A", 10), PackageStatus.TO_CHECK,
                    null, null, NOW, WORKER, 2, null, null, null, false, 2, NOW.plusSeconds(90), WORKER,
                    new BigDecimal("60"), new BigDecimal("40"), new BigDecimal("40"), new BigDecimal("12.5"),
                    new BigDecimal("16"), true, null, null, null, null, null);
            List<CartonCheck.PrintSet> sets = List.of(new CartonCheck.PrintSet(NOW, WORKER, 1),
                    new CartonCheck.PrintSet(NOW.plusSeconds(30), OTHER, 1));
            CartonCheck stale = new CartonCheck(UUID.randomUUID(), "SO-1", PackStatus.IN_PROGRESS, NOW, WORKER, null,
                    null, List.of(carton), 1, sets, Map.of(id, NOW.plusSeconds(60)));
            assertThat(stale.printSetStale()).as("version 2 issued after the latest print").isTrue();
            assertThat(stale.lastPrintSet()).isEqualTo(sets.get(1));

            CartonCheck current = new CartonCheck(UUID.randomUUID(), "SO-1", PackStatus.IN_PROGRESS, NOW, WORKER, null,
                    null, List.of(carton), 1, sets, Map.of(id, NOW.plusSeconds(20)));
            assertThat(current.printSetStale()).isFalse();
            assertThat(current.currentPrintSet()).as("the first print after version 2").isEqualTo(sets.get(1));
        }

        @Test
        @DisplayName("PENDING or CANCELLED: PACK_STATE_CONFLICT; a session with no label to print: LABEL_NOT_PRINTED")
        void refusals() {
            assertCode(() -> pending().printSet(WORKER, NOW), ErrorCode.PACK_STATE_CONFLICT);
            assertCode(() -> session(PackStatus.CANCELLED, 0).printSet(WORKER, NOW), ErrorCode.PACK_STATE_CONFLICT);
            CartonCheck unlabelled = started();
            assertCode(() -> unlabelled.printSet(WORKER, NOW), ErrorCode.LABEL_NOT_PRINTED);
            assertThat(unlabelled.lastPrintSet()).isNull();
            assertThat(unlabelled.changedCartons()).extracting(Carton::lpn).as("only what receive added")
                    .containsExactlyInAnyOrder("LPN-A1", "LPN-A2", "LPN-B1");
        }

        @Test
        @DisplayName("anyone who works at the station may print it: no owner check, unlike a reprint")
        void noOwnerCheck() {
            CartonCheck check = started();
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            // OTHER did not start the session and is no manager: the domain asks no owner (the service does not either).
            assertThat(check.printSet(OTHER, NOW)).hasSize(3);
        }

        @Test
        @DisplayName("markPrinted: a lone label printed; a carton with no label or one removed was printed for nothing")
        void markPrinted() {
            CartonCheck check = started();
            check.remove("LPN-B1", null, WORKER, NOW);
            check.label(List.of("LPN-A1"), specs(), DIVISOR, WORKER, NOW);
            Carton a1 = check.carton("LPN-A1").orElseThrow();
            assertThat(a1.needsReprint()).as("labelled, not printed").isTrue();
            check.markPrinted(List.of(a1), OTHER, NOW);
            assertThat(a1.needsReprint()).isFalse();
            assertThat(a1.labelPrintedBy()).isEqualTo(OTHER);
            assertThatThrownBy(() -> check.markPrinted(List.of(check.carton("LPN-A2").orElseThrow()), WORKER, NOW))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> check.markPrinted(List.of(check.carton("LPN-B1").orElseThrow()), WORKER, NOW))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(check.lastPrintSet()).as("a lone print is not the set").isNull();
        }
    }

    @Nested
    @DisplayName("complete: the order of 08 §4.4 step 8")
    class Complete {

        @Test
        @DisplayName("the set not printed comes first, whatever the cartons are: PACK_PRINT_SET_NOT_PRINTED")
        void noPrintSet() {
            CartonCheck check = started();
            assertCode(() -> check.complete(false, null, false, wanted(20, 5), skus()),
                    ErrorCode.PACK_PRINT_SET_NOT_PRINTED);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            check.markPrinted(check.cartons(), WORKER, NOW);
            assertThat(check.cartons()).as("the labels were printed on their own, one by one").allMatch(Carton::labelPrinted);
            assertCode(() -> check.complete(false, null, false, wanted(20, 5), skus()),
                    ErrorCode.PACK_PRINT_SET_NOT_PRINTED);
            check.printSet(WORKER, NOW);
            assertThat(check.complete(false, null, false, wanted(20, 5), skus()).cartons()).hasSize(3);
        }

        @Test
        @DisplayName("then a carton with no label: LABEL_NOT_PRINTED naming it, in fieldErrors; a removed carton never blocks")
        void aCartonWithoutALabel() {
            CartonCheck check = started();
            check.label(List.of("LPN-A1", "LPN-A2"), specs(), DIVISOR, WORKER, NOW);
            check.printSet(WORKER, NOW);
            assertThatThrownBy(() -> check.complete(false, null, true, wanted(20, 5), skus()))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.LABEL_NOT_PRINTED);
                        assertThat(e.getMessage()).contains("LPN-B1").doesNotContain("LPN-A1");
                        assertThat(e.fieldErrors()).singleElement()
                                .satisfies(f -> assertThat(f.field()).isEqualTo("cartons[LPN-B1]"));
                    });
            check.remove("LPN-B1", "dented", WORKER, NOW);
            assertThat(check.complete(true, "b1 damaged", true, wanted(20, 5), skus()).cartons())
                    .extracting(Carton::lpn).containsExactlyInAnyOrder("LPN-A1", "LPN-A2");
        }

        @Test
        @DisplayName("then a label to print: LABEL_REPRINT_NEEDED for one printed again, for a carton received after the set "
                + "(labelled, never printed), and for one labelled the old way - until it is printed")
        void aLabelToPrint() {
            CartonCheck check = started();
            labelAll(check);
            check.reprint("LPN-A1", CartonCheck.ReprintReason.TORN, SPEC, DIVISOR, false, null, WORKER, NOW);
            check.receive(List.of(picked("LPN-A3", LINE_A, "SKU-A", 10)), UUID::randomUUID);
            check.label(List.of("LPN-A3"), specs(), DIVISOR, WORKER, NOW);
            assertThat(check.carton("LPN-A1").orElseThrow().needsReprint()).isTrue();
            assertThat(check.carton("LPN-A3").orElseThrow().needsReprint()).as("never printed").isTrue();
            assertThat(check.carton("LPN-A3").orElseThrow().labelPrintedAt()).isNull();
            assertThat(check.carton("LPN-A2").orElseThrow().needsReprint()).isFalse();
            assertThatThrownBy(() -> check.complete(false, null, true, wanted(30, 5), skus()))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.LABEL_REPRINT_NEEDED);
                        assertThat(e.getMessage()).contains("LPN-A1", "LPN-A3").doesNotContain("LPN-A2");
                    });
            check.markPrinted(List.of(check.carton("LPN-A1").orElseThrow()), WORKER, NOW);
            assertCode(() -> check.complete(false, null, true, wanted(30, 5), skus()), ErrorCode.LABEL_REPRINT_NEEDED);
            check.markPrinted(List.of(check.carton("LPN-A3").orElseThrow()), WORKER, NOW);
            assertThat(check.complete(false, null, true, wanted(30, 5), skus()).cartons()).hasSize(4);
        }

        @Test
        @DisplayName("a carton labelled the old way needs its label printed, though its version was 'printed'")
        void legacyLabel() {
            UUID id = UUID.randomUUID();
            Carton legacy = new Carton(id, 1, "SO-1-C1", picked("LPN-A1", LINE_A, "SKU-A", 10), PackageStatus.LABELED,
                    NOW, WORKER, NOW, WORKER, 1, null, null, null, true, 1, NOW, WORKER, new BigDecimal("60"),
                    new BigDecimal("40"), new BigDecimal("40"), new BigDecimal("12.5"), new BigDecimal("16"), true,
                    null, null, null, null, null);
            CartonCheck check = new CartonCheck(UUID.randomUUID(), "SO-1", PackStatus.IN_PROGRESS, NOW, WORKER, null,
                    null, List.of(legacy), 1, new CartonCheck.PrintSet(NOW, WORKER, 1));
            assertCode(() -> check.complete(false, null, false, wanted(10, 0), skus()), ErrorCode.LABEL_REPRINT_NEEDED);
            check.reprint("LPN-A1", CartonCheck.ReprintReason.OTHER, SPEC, DIVISOR, false, null, WORKER, NOW);
            assertCode(() -> check.complete(false, null, false, wanted(10, 0), skus()), ErrorCode.LABEL_REPRINT_NEEDED);
            check.printSet(WORKER, NOW);
            assertThat(check.complete(false, null, false, wanted(10, 0), skus()).cartons()).hasSize(1);
        }

        @Test
        @DisplayName("every carton TO_CHECK, none scanned: the print is the check - they ship LABELED, checked_at and "
                + "checked_by set; one scanned before keeps its own")
        void toCheckCartonsShipWithoutAScan() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            check.printSet(WORKER, NOW);
            Completion all = check.complete(false, null, false, wanted(20, 5), skus());
            assertThat(all.cartons()).hasSize(3);
            Instant later = NOW.plusSeconds(60);
            UUID shipment = UUID.randomUUID();
            check.ship(all, shipment, MANAGER, later);
            assertThat(check.cartons()).allSatisfy(c -> {
                assertThat(c.status()).isEqualTo(PackageStatus.LABELED);
                assertThat(c.shipmentId()).isEqualTo(shipment);
                assertThat(c.labelVerified()).as("nobody scanned a label").isFalse();
            });
            assertThat(check.carton("LPN-A1").orElseThrow().checkedAt()).as("scanned before: kept").isEqualTo(NOW);
            assertThat(check.carton("LPN-A1").orElseThrow().checkedBy()).isEqualTo(WORKER);
            assertThat(check.carton("LPN-A2").orElseThrow().checkedAt()).isEqualTo(later);
            assertThat(check.carton("LPN-A2").orElseThrow().checkedBy()).isEqualTo(MANAGER);
            assertThat(check.status()).isEqualTo(PackStatus.COMPLETED);
        }

        @Test
        @DisplayName("then nothing to ship: every carton removed gives PACK_NOTHING_TO_SHIP")
        void nothingToShip() {
            CartonCheck check = started();
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            check.printSet(WORKER, NOW);
            for (String lpn : List.of("LPN-A1", "LPN-A2", "LPN-B1")) {
                check.remove(lpn, null, WORKER, NOW);
            }
            assertCode(() -> check.complete(true, "all damaged", true, wanted(20, 5), skus()),
                    ErrorCode.PACK_NOTHING_TO_SHIP);
        }

        @Test
        @DisplayName("then missing units: PACKING_INCOMPLETE without a partial request, naming the SKU")
        void missingUnits() {
            CartonCheck check = started();
            check.remove("LPN-A2", null, WORKER, NOW);
            check.check("LPN-A1", WORKER, NOW);
            check.check("LPN-B1", WORKER, NOW);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            assertThatThrownBy(() -> check.complete(false, null, true, wanted(20, 5), skus()))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.PACKING_INCOMPLETE);
                        assertThat(e.getMessage()).contains("SKU-A").contains("10 of 20");
                    });
        }

        @Test
        @DisplayName("a partial request on an order that does not allow it: PACK_PARTIAL_NOT_ALLOWED")
        void partialNotAllowed() {
            CartonCheck check = shortOfOneCarton();
            assertCode(() -> check.complete(true, "one carton damaged", false, wanted(20, 5), skus()),
                    ErrorCode.PACK_PARTIAL_NOT_ALLOWED);
        }

        @Test
        @DisplayName("allowed but without a note: VALIDATION_FAILED; a blank note too")
        void partialNeedsNote() {
            CartonCheck check = shortOfOneCarton();
            assertCode(() -> check.complete(true, null, true, wanted(20, 5), skus()), ErrorCode.VALIDATION_FAILED);
            assertCode(() -> check.complete(true, "  ", true, wanted(20, 5), skus()), ErrorCode.VALIDATION_FAILED);
        }

        @Test
        @DisplayName("allowed with a note: a partial completion carrying the labelled cartons and what is missing")
        void partialOk() {
            CartonCheck check = shortOfOneCarton();
            Completion completion = check.complete(true, "one carton damaged", true, wanted(20, 5), skus());
            assertThat(completion.partial()).isTrue();
            assertThat(completion.cartons()).extracting(Carton::lpn).containsExactlyInAnyOrder("LPN-A1", "LPN-B1");
            assertThat(completion.missing()).singleElement().satisfies(m -> {
                assertThat(m.sku()).isEqualTo("SKU-A");
                assertThat(m.wanted()).isEqualTo(20);
                assertThat(m.labeled()).isEqualTo(10);
            });
        }

        @Test
        @DisplayName("wanted less than a carton (units closed before) is covered: a full completion")
        void wantedCovered() {
            CartonCheck check = shortOfOneCarton();
            Completion completion = check.complete(false, null, false, wanted(10, 5), skus());
            assertThat(completion.partial()).isFalse();
            assertThat(completion.missing()).isEmpty();
        }

        @Test
        @DisplayName("an order line with no carton at all is missing too")
        void lineWithoutCarton() {
            CartonCheck check = started();
            check.remove("LPN-B1", null, WORKER, NOW);
            check.check("LPN-A1", WORKER, NOW);
            check.check("LPN-A2", WORKER, NOW);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            assertCode(() -> check.complete(false, null, true, wanted(20, 5), skus()), ErrorCode.PACKING_INCOMPLETE);
        }

        @Test
        @DisplayName("a carton already in a shipment does not ship again, and is not 'to ship'")
        void shippedCartonsStay() {
            CartonCheck check = started();
            labelAll(check);
            Completion first = check.complete(false, null, false, wanted(20, 5), skus());
            UUID shipment = UUID.randomUUID();
            check.ship(first, shipment, WORKER, NOW);
            assertThat(check.cartons()).extracting(Carton::shipmentId).containsOnly(shipment);
            // COMPLETED now: a second completion is a state conflict, not a second shipment.
            assertCode(() -> check.complete(false, null, false, wanted(20, 5), skus()), ErrorCode.PACK_STATE_CONFLICT);
        }

        private CartonCheck shortOfOneCarton() {
            CartonCheck check = started();
            check.remove("LPN-A2", null, WORKER, NOW);
            check.check("LPN-A1", WORKER, NOW);
            check.check("LPN-B1", WORKER, NOW);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            return check;
        }
    }

    @Nested
    @DisplayName("closeRest: the rest of the order closed (17 §4.8 step 33, WF4-CLOSE-REST 2026-11-13)")
    class CloseRest {

        private final UUID sales = UUID.randomUUID();

        @Test
        @DisplayName("the labelled cartons stay - in a shipment or not; TO_CHECK and CHECKED ones are REMOVED for "
                + "REMAINDER_CLOSED by who closed it; with a labelled carton still to ship the session stays IN_PROGRESS")
        void labelledStayTheRestIsRemoved() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            check.label(List.of("LPN-A1"), specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            check.check("LPN-A2", WORKER, NOW);
            assertThat(check.anyLabeled()).isTrue();
            List<Carton> removed = check.closeRest(sales, NOW.plusSeconds(1));
            assertThat(removed).extracting(Carton::lpn).containsExactlyInAnyOrder("LPN-A2", "LPN-B1");
            assertThat(removed).allSatisfy(c -> {
                assertThat(c.status()).isEqualTo(PackageStatus.REMOVED);
                assertThat(c.removalReason()).isEqualTo(RemovalReason.REMAINDER_CLOSED);
                assertThat(c.removedBy()).isEqualTo(sales);
            });
            assertThat(check.carton("LPN-A1").orElseThrow().status()).isEqualTo(PackageStatus.LABELED);
            assertThat(check.status()).isEqualTo(PackStatus.IN_PROGRESS);
            // Cartons removed since the set was made: it is made again before "Đã kiểm thùng" (owner decision 05/12/2026).
            assertThat(check.printSetStale()).isTrue();
            assertCode(() -> check.complete(false, null, false, wanted(10, 0), skus()), ErrorCode.PACK_PRINT_SET_STALE);
            check.printSet(WORKER, NOW.plusSeconds(2));
            Completion rest = check.complete(false, null, false, wanted(10, 0), skus());
            assertThat(rest.partial()).as("the labelled carton is all the order still wants").isFalse();
            assertThat(rest.cartons()).extracting(Carton::lpn).containsExactly("LPN-A1");
        }

        @Test
        @DisplayName("every labelled carton in a shipment already: the session is COMPLETED, by who closed the rest; again: "
                + "nothing changes")
        void completedWhenNothingIsLeftToShip() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            check.label(List.of("LPN-A1"), specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            check.remove("LPN-A2", "móp", WORKER, NOW);
            check.remove("LPN-B1", "móp", WORKER, NOW);
            Completion part = check.complete(true, "giao trước", true, wanted(20, 5), skus());
            check.ship(part, UUID.randomUUID(), WORKER, NOW);
            check.receive(List.of(picked("LPN-A3", LINE_A, "SKU-A", 10)), UUID::randomUUID);
            check.saved();
            assertThat(check.closeRest(sales, NOW.plusSeconds(1))).extracting(Carton::lpn).containsExactly("LPN-A3");
            assertThat(check.carton("LPN-A2").orElseThrow().removalReason()).as("left as it was")
                    .isEqualTo(RemovalReason.DAMAGED);
            assertThat(check.status()).isEqualTo(PackStatus.COMPLETED);
            assertThat(check.completedBy()).isEqualTo(sales);
            assertThat(check.completedAt()).isEqualTo(NOW.plusSeconds(1));
            assertThat(check.sessionChanged()).isTrue();
            assertThat(check.closeRest(sales, NOW.plusSeconds(2))).isEmpty();
        }

        @Test
        @DisplayName("nothing labelled: anyLabeled is false - the caller cancels the session whole, for REMAINDER_CLOSED")
        void nothingLabelled() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            assertThat(check.anyLabeled()).isFalse();
            List<Carton> removed = check.cancel(NOW, java.util.Set.of(), RemovalReason.REMAINDER_CLOSED, sales);
            assertThat(removed).hasSize(3).allSatisfy(c -> {
                assertThat(c.removalReason()).isEqualTo(RemovalReason.REMAINDER_CLOSED);
                assertThat(c.removedBy()).isEqualTo(sales);
            });
            assertThat(check.status()).isEqualTo(PackStatus.CANCELLED);
        }
    }

    @Nested
    @DisplayName("cancel: the order was cancelled before any label (08 BR-04)")
    class Cancel {

        @Test
        @DisplayName("every carton not shipped is REMOVED for ORDER_CANCELLED with no worker; the session is CANCELLED")
        void cancel() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            List<Carton> removed = check.cancel(NOW.plusSeconds(1), java.util.Set.of());
            assertThat(removed).hasSize(3);
            assertThat(check.cartons()).allSatisfy(c -> {
                assertThat(c.status()).isEqualTo(PackageStatus.REMOVED);
                assertThat(c.removalReason()).isEqualTo(RemovalReason.ORDER_CANCELLED);
                assertThat(c.removedBy()).isNull();
            });
            assertThat(check.status()).isEqualTo(PackStatus.CANCELLED);
            assertThat(check.sessionChanged()).isTrue();
        }

        @Test
        @DisplayName("a shipped carton is untouched; an already removed one is not removed twice")
        void shippedAndRemovedUntouched() {
            CartonCheck check = started();
            check.remove("LPN-B1", "dented", WORKER, NOW);
            check.check("LPN-A1", WORKER, NOW);
            check.check("LPN-A2", WORKER, NOW);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            Completion completion = check.complete(true, "b1 damaged", true, wanted(20, 5), skus());
            UUID shipment = UUID.randomUUID();
            check.ship(completion, shipment, WORKER, NOW);
            assertThat(check.cancel(NOW, java.util.Set.of())).isEmpty();
            assertThat(check.carton("LPN-A1").orElseThrow().status()).isEqualTo(PackageStatus.LABELED);
            assertThat(check.carton("LPN-B1").orElseThrow().removalReason()).isEqualTo(RemovalReason.DAMAGED);
        }

        @Test
        @DisplayName("a carton of a shipment the cancellation cancelled is removed too and leaves that shipment; a carton of "
                + "a shipment that did not cancel (part of it left on a vehicle) keeps it")
        void cartonsOfCancelledShipments() {
            CartonCheck check = started();
            labelAll(check);
            Completion all = check.complete(false, null, false, wanted(20, 5), skus());
            UUID cancelled = UUID.randomUUID();
            UUID kept = UUID.randomUUID();
            // Two cartons ship in a shipment that cancels, the third in one that stays (shipments are per completion;
            // the split is the store's rows, here set by shipping twice through a second session view).
            check.ship(all, cancelled, WORKER, NOW);
            Carton stays = check.carton("LPN-B1").orElseThrow();
            // B1 was moved to another shipment, as a delivery batch would
            moveToShipment(check, stays, kept);

            List<Carton> removed = check.cancel(NOW, java.util.Set.of(cancelled));

            assertThat(removed).extracting(Carton::lpn).containsExactlyInAnyOrder("LPN-A1", "LPN-A2");
            assertThat(removed).allSatisfy(c -> {
                assertThat(c.status()).isEqualTo(PackageStatus.REMOVED);
                assertThat(c.removalReason()).isEqualTo(RemovalReason.ORDER_CANCELLED);
                assertThat(c.shipmentId()).as("a removed carton is in no shipment (ck_package_shipped)").isNull();
            });
            assertThat(stays.status()).isEqualTo(PackageStatus.LABELED);
            assertThat(stays.shipmentId()).isEqualTo(kept);
            assertThat(check.status()).isEqualTo(PackStatus.CANCELLED);
        }

        private void moveToShipment(CartonCheck check, Carton carton, UUID shipment) {
            // The domain ships whole completions; a carton in another shipment is a stored fact the store rehydrates.
            CartonCheck.Completion one = new CartonCheck.Completion(List.of(carton), true, List.of());
            check.ship(one, shipment, WORKER, NOW);
        }

        @Test
        @DisplayName("a cancelled shipment's id that matches no carton changes nothing for the cartons not in a shipment")
        void unknownCancelledShipment() {
            CartonCheck check = started();
            assertThat(check.cancel(NOW, java.util.Set.of(UUID.randomUUID()))).hasSize(3);
        }

        @Test
        @DisplayName("cancelling twice is harmless")
        void twice() {
            CartonCheck check = started();
            assertThat(check.cancel(NOW, java.util.Set.of())).hasSize(3);
            check.saved();
            assertThat(check.cancel(NOW, java.util.Set.of())).isEmpty();
            assertThat(check.sessionChanged()).isFalse();
        }
    }

    @Test
    @DisplayName("labeledUnitsOf counts only LABELED cartons of the line; changed cartons clear on saved()")
    void readingAndSaving() {
        CartonCheck check = started();
        check.check("LPN-A1", WORKER, NOW);
        check.label(null, specs(), DIVISOR, WORKER, NOW);
        scanLabels(check);
        assertThat(check.labeledUnitsOf(LINE_A)).isEqualTo(10);
        assertThat(check.labeledUnitsOf(LINE_B)).isZero();
        assertThat(check.changedCartons()).isNotEmpty();
        check.saved();
        assertThat(check.changedCartons()).isEmpty();
        assertThat(check.cartons()).allSatisfy(c -> assertThat(c.stored()).isTrue());
        assertThatThrownBy(() -> check.cartons().add(null)).isInstanceOf(UnsupportedOperationException.class);
        assertThat(new ArrayList<>(check.cartons())).hasSize(3);
    }

    @Nested
    @DisplayName("RTM-RTDCANCEL: a shipment cancelled before dispatch (09 §5.1, 08 §5.1)")
    class CancelledShipment {

        private UUID shipped(CartonCheck check) {
            labelAll(check);
            UUID shipment = UUID.randomUUID();
            check.ship(check.complete(false, null, false, wanted(20, 5), skus()), shipment, WORKER, NOW);
            check.saved();
            return shipment;
        }

        @Test
        @DisplayName("every carton leaves the shipment REMOVED - the marked ones DAMAGED, the others SHIPMENT_CANCELLED, "
                + "with who and why - and a COMPLETED session is IN_PROGRESS again")
        void cartonsLeaveAndTheSessionReopens() {
            CartonCheck check = started();
            UUID shipment = shipped(check);
            assertThat(check.status()).isEqualTo(PackStatus.COMPLETED);
            UUID damaged = check.carton("LPN-A1").orElseThrow().id();

            List<Carton> removed = check.cancelShipment(shipment, java.util.Set.of(damaged), "truck damaged them",
                    MANAGER, NOW.plusSeconds(60));

            assertThat(removed).hasSize(3);
            assertThat(check.cartons()).allSatisfy(c -> {
                assertThat(c.status()).isEqualTo(PackageStatus.REMOVED);
                assertThat(c.shipmentId()).isNull();
                assertThat(c.removedBy()).isEqualTo(MANAGER);
                assertThat(c.removalNote()).isEqualTo("truck damaged them");
            });
            assertThat(check.carton("LPN-A1").orElseThrow().removalReason()).isEqualTo(RemovalReason.DAMAGED);
            assertThat(check.carton("LPN-A2").orElseThrow().removalReason()).isEqualTo(RemovalReason.SHIPMENT_CANCELLED);
            assertThat(check.status()).isEqualTo(PackStatus.IN_PROGRESS);
            assertThat(check.completedAt()).isNull();
            assertThat(check.sessionChanged()).isTrue();
            assertThat(check.changedCartons()).hasSize(3);
        }

        @Test
        @DisplayName("the replacements are received, checked and completed in the reopened session; a carton put back "
                + "and picked again under a new line is the live one its LPN answers")
        void replacementsCompleteAgain() {
            CartonCheck check = started();
            UUID shipment = shipped(check);
            check.cancelShipment(shipment, java.util.Set.of(), "re-plan", MANAGER, NOW);
            List<Carton> added = check.receive(List.of(picked("LPN-A2", LINE_A, "SKU-A", 10),
                    picked("LPN-A9", LINE_A, "SKU-A", 10), picked("LPN-B9", LINE_B, "SKU-B", 5)), UUID::randomUUID);
            assertThat(added).hasSize(3);
            assertThat(check.carton("LPN-A2").orElseThrow().status()).isEqualTo(PackageStatus.TO_CHECK);
            check.check("LPN-A2", WORKER, NOW);
            check.check("LPN-A9", WORKER, NOW);
            check.check("LPN-B9", WORKER, NOW);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            scanAndPrint(check);
            Completion again = check.complete(false, null, false, wanted(20, 5), skus());
            assertThat(again.cartons()).hasSize(3);
            assertThat(again.partial()).isFalse();
            check.ship(again, UUID.randomUUID(), WORKER, NOW);
            assertThat(check.status()).isEqualTo(PackStatus.COMPLETED);
        }

        @Test
        @DisplayName("a damaged carton not in the shipment is VALIDATION_FAILED; a shipment with no carton of the session "
                + "is SHIPMENT_STATE_CONFLICT; nothing changes")
        void refusals() {
            CartonCheck check = started();
            UUID shipment = shipped(check);
            assertCode(() -> check.cancelShipment(shipment, java.util.Set.of(UUID.randomUUID()), "x", MANAGER, NOW),
                    ErrorCode.VALIDATION_FAILED);
            assertCode(() -> check.cancelShipment(UUID.randomUUID(), java.util.Set.of(), "x", MANAGER, NOW),
                    ErrorCode.SHIPMENT_STATE_CONFLICT);
            assertThat(check.status()).isEqualTo(PackStatus.COMPLETED);
            assertThat(check.cartons()).extracting(Carton::status).containsOnly(PackageStatus.LABELED);
            assertThat(check.changedCartons()).isEmpty();
        }
    }

    @Nested
    @DisplayName("verifyLabel: the second scan, the label of that very carton (owner decisions LC-KHOP-0212, LC-Q1)")
    class VerifyLabel {

        private CartonCheck issued() {
            CartonCheck check = started();
            check.check("LPN-A1", WORKER, NOW);
            check.label(null, specs(), DIVISOR, WORKER, NOW);
            return check;
        }

        private String code(CartonCheck check, String lpn) {
            return check.carton(lpn).orElseThrow().labelBarcode();
        }

        @Test
        @DisplayName("its own label: the carton is LABELED and the version scanned is recorded; the same again changes nothing")
        void ownLabel() {
            CartonCheck check = issued();
            CartonCheck.LabelScan scan = check.verifyLabel("LPN-A1", code(check, "LPN-A1"), WORKER, NOW);
            assertThat(scan.repeated()).isFalse();
            Carton a1 = check.carton("LPN-A1").orElseThrow();
            assertThat(a1.status()).isEqualTo(PackageStatus.LABELED);
            assertThat(a1.labelVerified()).isTrue();
            assertThat(a1.labelVerifiedVersion()).isEqualTo(1);
            assertThat(check.verifyLabel("lpn-a1", code(check, "LPN-A1").toLowerCase(), WORKER, NOW).repeated()).isTrue();
        }

        @Test
        @DisplayName("LC-LPN-FIRST: a carton whose LPN was not scanned is refused LPN_NOT_SCANNED_FIRST, and stays TO_CHECK")
        void refusesATooCheckCarton() {
            CartonCheck check = issued();
            assertCode(() -> check.verifyLabel("LPN-A2", code(check, "LPN-A2"), WORKER, NOW),
                    ErrorCode.LPN_NOT_SCANNED_FIRST);
            assertThat(check.carton("LPN-A2").orElseThrow().status()).isEqualTo(PackageStatus.TO_CHECK);
            check.check("LPN-A2", WORKER, NOW);
            check.verifyLabel("LPN-A2", code(check, "LPN-A2"), WORKER, NOW);
            assertThat(check.carton("LPN-A2").orElseThrow().status()).isEqualTo(PackageStatus.LABELED);
        }

        @Test
        @DisplayName("a code without -V<n> is the latest version (LC-Q5)")
        void withoutVersion() {
            CartonCheck check = issued();
            check.verifyLabel("LPN-A1", check.carton("LPN-A1").orElseThrow().labelCode(), WORKER, NOW);
            assertThat(check.carton("LPN-A1").orElseThrow().labelVerified()).isTrue();
        }

        @Test
        @DisplayName("the label of another carton of the order: LABEL_NOT_FOR_CARTON naming it, no swap")
        void anotherCartonsLabel() {
            CartonCheck check = issued();
            assertThatThrownBy(() -> check.verifyLabel("LPN-A1", code(check, "LPN-A2"), WORKER, NOW))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.LABEL_NOT_FOR_CARTON);
                        assertThat(e.details()).containsEntry("lpn", "LPN-A2");
                    });
            assertThat(check.carton("LPN-A1").orElseThrow().status()).isEqualTo(PackageStatus.CHECKED);
        }

        @Test
        @DisplayName("an LPN in the label field, a code that is no label of the order, a carton with no label")
        void wrongScans() {
            CartonCheck check = issued();
            assertCode(() -> check.verifyLabel("LPN-A1", "LPN-A2", WORKER, NOW), ErrorCode.LPN_SCANNED_AS_LABEL);
            assertCode(() -> check.verifyLabel("LPN-A1", "SO-OTHER-C1-V1", WORKER, NOW), ErrorCode.LABEL_NOT_IN_SESSION);
            assertCode(() -> check.verifyLabel("LPN-A1", check.carton("LPN-A1").orElseThrow().labelCode() + "-V9", WORKER, NOW),
                    ErrorCode.LABEL_NOT_IN_SESSION);
            assertCode(() -> started().verifyLabel("LPN-A1", "X", WORKER, NOW), ErrorCode.LABEL_NOT_PRINTED);
            assertCode(() -> check.verifyLabel("LPN-NOPE", "X", WORKER, NOW), ErrorCode.CARTON_NOT_IN_TASK);
        }

        @Test
        @DisplayName("a label printed again voids the old one; completing waits for the new one to be printed (no scan)")
        void reprintVoidsTheOld() {
            CartonCheck check = started();
            labelAll(check);
            String old = code(check, "LPN-A1");
            check.reprint("LPN-A1", CartonCheck.ReprintReason.TORN, SPEC, DIVISOR, false, null, WORKER, NOW);
            Carton a1 = check.carton("LPN-A1").orElseThrow();
            assertThat(a1.labelVersion()).isEqualTo(2);
            assertThat(a1.labelVerified()).as("scanned at version 1 only").isFalse();
            assertThat(check.printsMade()).extracting(CartonCheck.LabelPrint::reason).contains(CartonCheck.ReprintReason.TORN);
            assertThatThrownBy(() -> check.verifyLabel("LPN-A1", old, WORKER, NOW))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.errorCode()).isEqualTo(ErrorCode.LABEL_VOIDED);
                        assertThat(e.details()).containsEntry("currentVersion", 2);
                    });
            assertThat(a1.needsReprint()).as("the new label was not printed").isTrue();
            assertCode(() -> check.complete(false, null, true, wanted(20, 5), skus()), ErrorCode.LABEL_REPRINT_NEEDED);
            check.markPrinted(List.of(a1), WORKER, NOW);
            assertThat(a1.needsReprint()).isFalse();
            assertThat(check.complete(false, null, true, wanted(20, 5), skus()).cartons()).hasSize(3);
        }

        @Test
        @DisplayName("a label code scanned in the LPN field: LABEL_SCANNED_AS_LPN, not a foreign carton")
        void labelInTheLpnField() {
            CartonCheck check = issued();
            assertCode(() -> check.check(code(check, "LPN-A2"), WORKER, NOW), ErrorCode.LABEL_SCANNED_AS_LPN);
            assertCode(() -> check.check("LPN-STRANGER", WORKER, NOW), ErrorCode.CARTON_NOT_IN_TASK);
        }

        @Test
        @DisplayName("a removed carton's label: LABEL_CARTON_REMOVED")
        void removedCartonsLabel() {
            CartonCheck check = issued();
            String doomed = code(check, "LPN-B1");
            check.remove("LPN-B1", null, WORKER, NOW);
            assertCode(() -> check.verifyLabel("LPN-A1", doomed, WORKER, NOW), ErrorCode.LABEL_CARTON_REMOVED);
        }
    }
}
