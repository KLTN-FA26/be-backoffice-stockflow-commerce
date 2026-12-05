package com.stockflow.warehouse.internal.domain;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.domain.GeoPoint;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.support.ReferenceRows;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class WarehouseTest {

    private static final UUID ID = UUID.fromString("0190a000-0000-7000-8000-000000000001");
    private static final GeoPoint POINT = ReferenceRows.WAREHOUSE_POINT;

    private static Warehouse hanoi() {
        return Warehouse.register(ID, "hn", "Kho Hà Nội", "1 Phố Huế", POINT, null, MapUnit.M,
                new BigDecimal("40"), new BigDecimal("25"));
    }

    private static ErrorCode errorOf(Runnable call) {
        try {
            call.run();
        } catch (BusinessException e) {
            return e.errorCode();
        }
        throw new AssertionError("expected a BusinessException");
    }

    @Nested
    @DisplayName("registering")
    class Registering {

        @Test
        @DisplayName("starts ACTIVE with an upper-cased prefix")
        void startsActive() {
            Warehouse warehouse = hanoi();

            assertThat(warehouse.status()).isEqualTo(WarehouseStatus.ACTIVE);
            assertThat(warehouse.prefix()).isEqualTo("HN");
            assertThat(warehouse.mapWidth()).isEqualByComparingTo("40");
        }

        @Test
        @DisplayName("refuses a prefix that could not be part of a location code")
        void refusesBadPrefix() {
            assertThat(errorOf(() -> Warehouse.register(ID, "H-N", "Kho", "1 Phố Huế", POINT, null,
                    MapUnit.M, BigDecimal.TEN, BigDecimal.TEN))).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(errorOf(() -> Warehouse.register(ID, "ABCDEFGHIJK", "Kho", "1 Phố Huế", POINT, null,
                    MapUnit.M, BigDecimal.TEN, BigDecimal.TEN))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        }

        @Test
        @DisplayName("refuses a blank name or address")
        void refusesBlankText() {
            assertThat(errorOf(() -> Warehouse.register(ID, "HN", " ", "1 Phố Huế", POINT, null,
                    MapUnit.M, BigDecimal.TEN, BigDecimal.TEN))).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(errorOf(() -> Warehouse.register(ID, "HN", "Kho", "", POINT, null,
                    MapUnit.M, BigDecimal.TEN, BigDecimal.TEN))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        }

        @Test
        @DisplayName("refuses a map without a positive size or a unit")
        void refusesBadMap() {
            assertThat(errorOf(() -> Warehouse.register(ID, "HN", "Kho", "1 Phố Huế", POINT, null,
                    MapUnit.M, BigDecimal.ZERO, BigDecimal.TEN))).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(errorOf(() -> Warehouse.register(ID, "HN", "Kho", "1 Phố Huế", POINT, null,
                    null, BigDecimal.TEN, BigDecimal.TEN))).isEqualTo(ErrorCode.VALIDATION_FAILED);
        }

        @Test
        @DisplayName("D146: keeps the address's point, and refuses a warehouse without one")
        void needsThePoint() {
            assertThat(hanoi().point()).isEqualTo(POINT);
            assertThat(errorOf(() -> Warehouse.register(ID, "HN", "Kho", "1 Phố Huế", null, null,
                    MapUnit.M, BigDecimal.TEN, BigDecimal.TEN))).isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_POINT_REQUIRED);
        }

        @Test
        @DisplayName("treats a blank return address as none")
        void blankReturnAddressIsNone() {
            Warehouse warehouse = Warehouse.register(ID, "HN", "Kho", "1 Phố Huế", POINT, "  ", MapUnit.M,
                    BigDecimal.TEN, BigDecimal.TEN);

            assertThat(warehouse.returnAddress()).isNull();
        }
    }

    @Nested
    @DisplayName("editing")
    class Editing {

        @Test
        @DisplayName("updates the details when the caller saw the current version")
        void updatesDetails() {
            Warehouse warehouse = hanoi();

            warehouse.updateDetails("Kho Hà Nội 2", "1 Phố Huế", "Kho trả hàng", 0L);

            assertThat(warehouse.name()).isEqualTo("Kho Hà Nội 2");
            assertThat(warehouse.address()).isEqualTo("1 Phố Huế");
            assertThat(warehouse.returnAddress()).isEqualTo("Kho trả hàng");

            // Left out, the address stays too: a client that only renames does not have to send it.
            warehouse.updateDetails("Kho Hà Nội 3", null, null, 0L);
            assertThat(warehouse.address()).isEqualTo("1 Phố Huế");
            assertThat(warehouse.point()).isEqualTo(POINT);
        }

        @Test
        @DisplayName("D146: the address is set once - another text is refused and nothing changes")
        void addressIsLocked() {
            Warehouse warehouse = hanoi();

            assertThat(errorOf(() -> warehouse.updateDetails("Kho mới", "2 Phố Huế", null, 0L)))
                    .isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_LOCKED);
            assertThat(errorOf(() -> warehouse.setAddressOnce("2 Phố Huế", POINT, 0L)))
                    .isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_LOCKED);
            assertThat(warehouse.name()).isEqualTo("Kho Hà Nội");
            assertThat(warehouse.address()).isEqualTo("1 Phố Huế");
        }

        @Test
        @DisplayName("D146: a warehouse registered before with no point has its address set once, text and point")
        void addressOfAnOldWarehouseIsSetOnce() {
            Warehouse old = new Warehouse(ID, "HN", "Kho", "Số 10 cũ", null, null, MapUnit.M, BigDecimal.TEN,
                    BigDecimal.TEN, WarehouseStatus.ACTIVE, BigDecimal.ONE, 4L, null);

            assertThat(errorOf(() -> old.updateDetails("Kho", "Số 10 mới", null, 4L)))
                    .as("the text alone, not through the one-time setting").isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_LOCKED);
            assertThat(errorOf(() -> old.setAddressOnce("Số 10 mới", null, 4L)))
                    .isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_POINT_REQUIRED);
            assertThat(errorOf(() -> old.setAddressOnce("Số 10 mới", POINT, 3L))).isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
            assertThat(errorOf(() -> old.setAddressOnce(" ", POINT, 4L))).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(old.point()).as("a refused setting changes nothing").isNull();

            old.setAddressOnce(" Số 10 mới ", POINT, 4L);
            assertThat(old.address()).isEqualTo("Số 10 mới");
            assertThat(old.point()).isEqualTo(POINT);
            assertThat(errorOf(() -> old.setAddressOnce("Số 10 mới", POINT, 4L)))
                    .as("once").isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_LOCKED);
        }

        @Test
        @DisplayName("refuses an edit made against an older version")
        void refusesStaleEdit() {
            assertThat(errorOf(() -> hanoi().updateDetails("X", "Y", null, 3L)))
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        }

        @Test
        @DisplayName("C43: the utilization factor starts at 100% and stays in (0, 1], four decimals at most")
        void utilizationFactor() {
            Warehouse warehouse = hanoi();
            assertThat(warehouse.utilizationFactor()).isEqualByComparingTo("1");

            warehouse.changeUtilizationFactor(new BigDecimal("0.85"));
            assertThat(warehouse.utilizationFactor()).isEqualByComparingTo("0.85");
            warehouse.changeUtilizationFactor(new BigDecimal("1.0000"));
            assertThat(warehouse.utilizationFactor()).isEqualByComparingTo("1");

            for (String refused : new String[] {"0", "-0.1", "1.0001", "0.00001"}) {
                assertThat(errorOf(() -> warehouse.changeUtilizationFactor(new BigDecimal(refused))))
                        .as(refused).isEqualTo(ErrorCode.VALIDATION_FAILED);
            }
            assertThat(errorOf(() -> warehouse.changeUtilizationFactor(null))).isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(warehouse.utilizationFactor()).as("a refused factor changes nothing").isEqualByComparingTo("1");
        }
    }

    @Nested
    @DisplayName("resizing the map (BR-06)")
    class Resizing {

        @Test
        @DisplayName("grows freely")
        void grows() {
            Warehouse warehouse = hanoi();

            warehouse.resizeMap(new BigDecimal("50"), new BigDecimal("30"), MapExtent.EMPTY);

            assertThat(warehouse.mapWidth()).isEqualByComparingTo("50");
            assertThat(warehouse.mapHeight()).isEqualByComparingTo("30");
        }

        @Test
        @DisplayName("shrinks down to exactly the farthest thing on the map")
        void shrinksToTheOccupiedExtent() {
            Warehouse warehouse = hanoi();

            warehouse.resizeMap(new BigDecimal("20"), new BigDecimal("10"),
                    new MapExtent(new BigDecimal("20"), new BigDecimal("10")));

            assertThat(warehouse.mapWidth()).isEqualByComparingTo("20");
        }

        @Test
        @DisplayName("refuses to leave anything outside")
        void refusesToCutAnythingOff() {
            MapExtent occupied = new MapExtent(new BigDecimal("20.001"), new BigDecimal("5"));

            assertThat(errorOf(() -> hanoi().resizeMap(new BigDecimal("20"), BigDecimal.TEN, occupied)))
                    .isEqualTo(ErrorCode.LAYOUT_OUT_OF_BOUNDS);
            assertThat(errorOf(() -> hanoi().resizeMap(BigDecimal.TEN, new BigDecimal("4.999"),
                    new MapExtent(BigDecimal.ONE, new BigDecimal("5"))))).isEqualTo(ErrorCode.LAYOUT_OUT_OF_BOUNDS);
        }
    }

    @Nested
    @DisplayName("status")
    class Status {

        @Test
        @DisplayName("deactivates and reactivates; repeating either is harmless")
        void togglesIdempotently() {
            Warehouse warehouse = hanoi();

            warehouse.deactivate();
            warehouse.deactivate();
            assertThat(warehouse.status()).isEqualTo(WarehouseStatus.INACTIVE);

            warehouse.activate();
            warehouse.activate();
            assertThat(warehouse.status()).isEqualTo(WarehouseStatus.ACTIVE);
        }
    }
}
