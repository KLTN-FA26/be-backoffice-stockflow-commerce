package com.stockflow.warehouse.internal.service;

import com.stockflow.common.error.BusinessException;
import com.stockflow.common.error.ErrorCode;
import com.stockflow.common.id.Identifiers;
import com.stockflow.common.security.Action;
import com.stockflow.common.security.PermissionCatalog;
import com.stockflow.common.security.PermissionCode;
import com.stockflow.support.IntegrationTest;
import com.stockflow.support.PostgresContainer;
import com.stockflow.support.ReferenceRows;
import com.stockflow.warehouse.internal.domain.MapUnit;
import com.stockflow.warehouse.internal.domain.Warehouse;
import com.stockflow.warehouse.internal.domain.WarehouseRepository;
import com.stockflow.warehouse.internal.domain.WarehouseStatus;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static com.stockflow.support.DemoData.WAREHOUSE_HCM;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Warehouses and zones through the application service, on a real Postgres with the demo seed
 * ({@code db/demo/V20260928009000}): warehouse {@code HCM}, a 60 x 40 map whose layout reaches
 * 60 x 38 - the north wall and east door at x = 60, the office area down to y = 38 - and zones
 * "Khu A - Ly giấy xanh" and "Khu B - Ly giấy đỏ". Every test rolls back.
 */
@IntegrationTest
@Import(PostgresContainer.class)
@Transactional
class WarehouseLayoutServiceIntegrationTest {

    private static final com.stockflow.common.domain.GeoPoint POINT = ReferenceRows.WAREHOUSE_POINT;

    @Autowired WarehouseLayoutService layout;
    @Autowired WarehouseRepository warehouseRepository;
    @Autowired PermissionCatalog permissionCatalog;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;

    private WarehouseSummary registerHanoi() {
        return layout.register(new RegisterWarehouseCommand("hn", "Kho Hà Nội", "1 Phố Huế", POINT.latitude(),
                POINT.longitude(), POINT.source().name(), null, MapUnit.M, new BigDecimal("40"), new BigDecimal("25")));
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
    @DisplayName("warehouses")
    class Warehouses {

        @Test
        @DisplayName("registers a warehouse with an upper-cased prefix")
        void registers() {
            WarehouseSummary hanoi = registerHanoi();

            assertThat(hanoi.prefix()).isEqualTo("HN");
            assertThat(hanoi.status()).isEqualTo(WarehouseStatus.ACTIVE);
            assertThat(hanoi.createdAt()).isNotNull();
            assertThat(jdbc.queryForObject("select prefix from warehouse.warehouse where id = ?",
                    String.class, hanoi.id())).isEqualTo("HN");
        }

        @Test
        @DisplayName("refuses a prefix already taken, in any case")
        void refusesDuplicatePrefix() {
            assertThat(errorOf(() -> layout.register(new RegisterWarehouseCommand("hcm", "Kho 2",
                    "Địa chỉ", POINT.latitude(), POINT.longitude(), POINT.source().name(), null, MapUnit.M, BigDecimal.TEN, BigDecimal.TEN))))
                    .isEqualTo(ErrorCode.WAREHOUSE_PREFIX_ALREADY_EXISTS);
        }

        /** The service checks first; the unique constraint is the net for two requests racing. */
        @Test
        @DisplayName("a duplicate that gets past the check is still reported as a duplicate prefix")
        void duplicateCaughtByTheConstraint() {
            Warehouse twin = Warehouse.register(Identifiers.newId(), "HCM", "Kho trùng", "Địa chỉ",
                    POINT, null, MapUnit.M, BigDecimal.TEN, BigDecimal.TEN);

            assertThat(errorOf(() -> warehouseRepository.save(twin)))
                    .isEqualTo(ErrorCode.WAREHOUSE_PREFIX_ALREADY_EXISTS);
        }

        @Test
        @DisplayName("updates the details and keeps the prefix")
        void updates() {
            WarehouseSummary hanoi = registerHanoi();
            assertThat(hanoi.utilizationFactor()).as("100% until the manager sets it (C43)").isEqualByComparingTo("1");

            WarehouseSummary updated = layout.update(new UpdateWarehouseCommand(hanoi.id(),
                    "Kho Hà Nội mới", "1 Phố Huế", "Kho trả hàng", new BigDecimal("45"),
                    new BigDecimal("25"), hanoi.version(), new BigDecimal("0.85")));

            assertThat(updated.prefix()).isEqualTo("HN");
            assertThat(updated.name()).isEqualTo("Kho Hà Nội mới");
            assertThat(updated.mapWidth()).isEqualByComparingTo("45");
            assertThat(updated.utilizationFactor()).isEqualByComparingTo("0.85");
            assertThat(updated.version()).isEqualTo(hanoi.version() + 1);
            entityManager.flush();
            assertThat(jdbc.queryForObject("select utilization_factor from warehouse.warehouse where id = ?",
                    BigDecimal.class, hanoi.id())).isEqualByComparingTo("0.85");

            // Absent, the factor stays: a client that does not know the capacity board does not reset it.
            WarehouseSummary renamed = layout.update(new UpdateWarehouseCommand(hanoi.id(), "Kho Hà Nội 3",
                    null, null, new BigDecimal("45"), new BigDecimal("25"), updated.version(), null));
            assertThat(renamed.utilizationFactor()).isEqualByComparingTo("0.85");
            assertThat(errorOf(() -> layout.update(new UpdateWarehouseCommand(hanoi.id(), "Kho Hà Nội 3",
                    "1 Phố Huế", null, new BigDecimal("45"), new BigDecimal("25"), renamed.version(),
                    BigDecimal.ZERO)))).as("C43: above 0").isEqualTo(ErrorCode.VALIDATION_FAILED);
        }

        @Test
        @DisplayName("D146: registers with the point; a missing or half point is refused, and nothing is written")
        void registersWithThePoint() {
            WarehouseSummary hanoi = registerHanoi();
            entityManager.flush();
            assertThat(jdbc.queryForMap("select latitude, longitude, geo_source from warehouse.warehouse where id = ?",
                    hanoi.id())).containsEntry("latitude", new BigDecimal("10.800000"))
                    .containsEntry("longitude", new BigDecimal("106.650000")).containsEntry("geo_source", "GOONG");

            assertThat(errorOf(() -> layout.register(new RegisterWarehouseCommand("hp", "Kho Hải Phòng", "Địa chỉ",
                    null, null, null, null, MapUnit.M, BigDecimal.TEN, BigDecimal.TEN))))
                    .isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_POINT_REQUIRED);
            assertThat(errorOf(() -> layout.register(new RegisterWarehouseCommand("hp", "Kho Hải Phòng", "Địa chỉ",
                    POINT.latitude(), null, "GOONG", null, MapUnit.M, BigDecimal.TEN, BigDecimal.TEN))))
                    .isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(errorOf(() -> layout.register(new RegisterWarehouseCommand("hp", "Kho Hải Phòng", "Địa chỉ",
                    new BigDecimal("48.85"), new BigDecimal("2.35"), "GOONG", null, MapUnit.M, BigDecimal.TEN,
                    BigDecimal.TEN)))).as("outside Vietnam").isEqualTo(ErrorCode.VALIDATION_FAILED);
            assertThat(warehouseRepository.existsByPrefix("HP")).isFalse();
        }

        @Test
        @DisplayName("D146: the address never changes once set - in the service and in the database")
        void addressIsLocked() {
            WarehouseSummary hanoi = registerHanoi();

            assertThat(errorOf(() -> layout.update(new UpdateWarehouseCommand(hanoi.id(), "Kho Hà Nội",
                    "2 Phố Huế", null, hanoi.mapWidth(), hanoi.mapHeight(), hanoi.version(), null))))
                    .isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_LOCKED);
            assertThat(errorOf(() -> layout.setAddress(new SetWarehouseAddressCommand(hanoi.id(), "2 Phố Huế",
                    new BigDecimal("10.9"), new BigDecimal("106.7"), "PIN", hanoi.version()))))
                    .isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_LOCKED);
            entityManager.flush();
            assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> jdbc.update(
                    "update warehouse.warehouse set latitude = 10.9 where id = ?", hanoi.id())))
                    .hasMessageContaining("tg_warehouse_address_set_once");
        }

        @Test
        @DisplayName("D146: a warehouse registered before with no point gets its address once; edits keep it")
        void oldWarehouseGetsItsAddressOnce() {
            WarehouseSummary hcm = layout.get(WAREHOUSE_HCM);
            assertThat(hcm.latitude()).as("the demo warehouse has no point").isNull();

            // Resending the same text (a client that edits the factor) is no change of address.
            WarehouseSummary renamed = layout.update(new UpdateWarehouseCommand(hcm.id(), hcm.name(), hcm.address(),
                    hcm.returnAddress(), hcm.mapWidth(), hcm.mapHeight(), hcm.version(), new BigDecimal("0.9")));
            assertThat(errorOf(() -> layout.update(new UpdateWarehouseCommand(hcm.id(), hcm.name(), "Địa chỉ khác",
                    null, hcm.mapWidth(), hcm.mapHeight(), renamed.version(), null))))
                    .as("the text alone, without its point").isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_LOCKED);

            WarehouseSummary set = layout.setAddress(new SetWarehouseAddressCommand(hcm.id(), "12 Đường Goong",
                    POINT.latitude(), POINT.longitude(), "PIN", renamed.version()));
            assertThat(set.address()).isEqualTo("12 Đường Goong");
            assertThat(set.latitude()).isEqualByComparingTo("10.8");
            assertThat(set.geoSource()).isEqualTo("PIN");
            assertThat(errorOf(() -> layout.setAddress(new SetWarehouseAddressCommand(hcm.id(), "Lần hai",
                    POINT.latitude(), POINT.longitude(), "GOONG", set.version())))).as("once")
                    .isEqualTo(ErrorCode.WAREHOUSE_ADDRESS_LOCKED);

            // Everything else of the warehouse is still edited, the address sent back or left out.
            WarehouseSummary edited = layout.update(new UpdateWarehouseCommand(hcm.id(), "Kho HCM", null,
                    "Cổng sau", hcm.mapWidth(), hcm.mapHeight(), set.version(), new BigDecimal("0.85")));
            assertThat(edited.address()).isEqualTo("12 Đường Goong");
            assertThat(edited.returnAddress()).isEqualTo("Cổng sau");
            assertThat(edited.utilizationFactor()).isEqualByComparingTo("0.85");
            assertThat(layout.get(hcm.id()).latitude()).isEqualByComparingTo("10.8");
            entityManager.flush();
        }

        @Test
        @DisplayName("refuses an edit based on an older version")
        void refusesStaleEdit() {
            WarehouseSummary hanoi = registerHanoi();

            assertThat(errorOf(() -> layout.update(new UpdateWarehouseCommand(hanoi.id(), "X", "Y",
                    null, hanoi.mapWidth(), hanoi.mapHeight(), hanoi.version() + 1, null))))
                    .isEqualTo(ErrorCode.OPTIMISTIC_LOCK);
        }

        @Test
        @DisplayName("shrinks the map exactly to what is on it, not a millimetre further (BR-06)")
        void shrinksOnlyToTheLayout() {
            WarehouseSummary hcm = layout.get(WAREHOUSE_HCM);

            assertThat(errorOf(() -> resize(hcm, "59.999", "40"))).isEqualTo(ErrorCode.LAYOUT_OUT_OF_BOUNDS);
            assertThat(errorOf(() -> resize(hcm, "60", "37.999"))).isEqualTo(ErrorCode.LAYOUT_OUT_OF_BOUNDS);
            assertThat(resize(hcm, "60", "38").mapHeight()).isEqualByComparingTo("38");
        }

        @Test
        @DisplayName("an INACTIVE area no longer holds the map open (issue #18 D3)")
        void inactiveAreasDoNotCount() {
            jdbc.update("update warehouse.area set status = 'INACTIVE' where code = 'OFFICE'");
            WarehouseSummary hcm = layout.get(WAREHOUSE_HCM);

            // Without the office (to 38) the lowest active thing is the demo's overflow area OVF01 (5-4), down to 36.
            assertThat(resize(hcm, "60", "36").mapHeight()).isEqualByComparingTo("36");
            assertThat(errorOf(() -> resize(layout.get(WAREHOUSE_HCM), "60", "35.999")))
                    .isEqualTo(ErrorCode.LAYOUT_OUT_OF_BOUNDS);
        }

        @Test
        @DisplayName("deactivates and reactivates")
        void togglesStatus() {
            UUID id = registerHanoi().id();

            assertThat(layout.deactivate(id).status()).isEqualTo(WarehouseStatus.INACTIVE);
            assertThat(layout.activate(id).status()).isEqualTo(WarehouseStatus.ACTIVE);
        }

        @Test
        @DisplayName("lists by prefix or name, filtered by status")
        void lists() {
            registerHanoi();

            assertThat(layout.list(new ListWarehousesQuery(0, 20, "hồ chí", null, null)).items())
                    .extracting(WarehouseSummary::prefix).containsExactly("HCM");
            assertThat(layout.list(new ListWarehousesQuery(0, 20, "hn", null, null)).items())
                    .extracting(WarehouseSummary::prefix).containsExactly("HN");
            assertThat(layout.list(new ListWarehousesQuery(0, 20, null, WarehouseStatus.INACTIVE, null))
                    .items()).isEmpty();
            // HCM is the demo seed's, DNI the demo history's (V20261128000200), HN this test's. Other classes'
            // StaffFixtures.otherWarehouse() rows (prefix T...) are committed in the shared database, so only these three
            // are checked for their order.
            assertThat(layout.list(new ListWarehousesQuery(0, 20, null, null, "prefix,desc")).items())
                    .extracting(WarehouseSummary::prefix).filteredOn(p -> List.of("HN", "HCM", "DNI").contains(p))
                    .containsExactly("HN", "HCM", "DNI");
        }

        @Test
        @DisplayName("an unknown id is WAREHOUSE_NOT_FOUND")
        void unknownWarehouse() {
            assertThat(errorOf(() -> layout.get(Identifiers.newId()))).isEqualTo(ErrorCode.WAREHOUSE_NOT_FOUND);
            assertThat(errorOf(() -> layout.deactivate(Identifiers.newId())))
                    .isEqualTo(ErrorCode.WAREHOUSE_NOT_FOUND);
        }

        private WarehouseSummary resize(WarehouseSummary current, String width, String height) {
            return layout.update(new UpdateWarehouseCommand(current.id(), current.name(),
                    current.address(), current.returnAddress(), new BigDecimal(width),
                    new BigDecimal(height), current.version(), null));
        }
    }

    @Nested
    @DisplayName("zones")
    class Zones {

        @Test
        @DisplayName("creates a zone with an upper-cased colour")
        void creates() {
            ZoneSummary zone = layout.createZone(new CreateZoneCommand(WAREHOUSE_HCM, "Khu C - Hộp giấy", "#ff8800"));

            assertThat(zone.color()).isEqualTo("#FF8800");
            assertThat(layout.listZones(WAREHOUSE_HCM)).extracting(ZoneSummary::name)
                    .containsExactly("Khu A - Ly giấy xanh", "Khu B - Ly giấy đỏ", "Khu C - Hộp giấy");
        }

        @Test
        @DisplayName("refuses a second zone with the same name in one warehouse, allows it in another")
        void namesAreUniquePerWarehouse() {
            assertThat(errorOf(() -> layout.createZone(
                    new CreateZoneCommand(WAREHOUSE_HCM, "Khu A - Ly giấy xanh", null))))
                    .isEqualTo(ErrorCode.ZONE_NAME_ALREADY_EXISTS);

            UUID hanoi = registerHanoi().id();
            assertThat(layout.createZone(new CreateZoneCommand(hanoi, "Khu A - Ly giấy xanh", null)).warehouseId())
                    .isEqualTo(hanoi);
        }

        @Test
        @DisplayName("renames a zone, but not onto another zone's name; keeping its own name is fine")
        void renames() {
            ZoneSummary a = zoneNamed("Khu A - Ly giấy xanh");

            assertThat(errorOf(() -> layout.updateZone(new UpdateZoneCommand(a.id(), "Khu B - Ly giấy đỏ",
                    null, a.version())))).isEqualTo(ErrorCode.ZONE_NAME_ALREADY_EXISTS);
            assertThat(layout.updateZone(new UpdateZoneCommand(a.id(), "Khu A - Ly giấy xanh", "#000000",
                    a.version())).color()).isEqualTo("#000000");
        }

        @Test
        @DisplayName("a name differing only in case is taken; re-casing a zone's own name is fine")
        void namesIgnoreCase() {
            assertThat(errorOf(() -> layout.createZone(
                    new CreateZoneCommand(WAREHOUSE_HCM, "KHU A - LY GIẤY XANH", null))))
                    .isEqualTo(ErrorCode.ZONE_NAME_ALREADY_EXISTS);
            assertThat(errorOf(() -> layout.createZone(
                    new CreateZoneCommand(WAREHOUSE_HCM, "khu b - ly giấy đỏ", null))))
                    .isEqualTo(ErrorCode.ZONE_NAME_ALREADY_EXISTS);

            ZoneSummary a = zoneNamed("Khu A - Ly giấy xanh");
            assertThat(errorOf(() -> layout.updateZone(new UpdateZoneCommand(a.id(), "KHU B - LY GIẤY ĐỎ",
                    null, a.version())))).isEqualTo(ErrorCode.ZONE_NAME_ALREADY_EXISTS);
            assertThat(layout.updateZone(new UpdateZoneCommand(a.id(), "KHU A - LY GIẤY XANH", null,
                    a.version())).name()).isEqualTo("KHU A - LY GIẤY XANH");
        }

        @Test
        @DisplayName("a zone of an unknown warehouse, or an unknown zone, is not found")
        void unknownTargets() {
            assertThat(errorOf(() -> layout.createZone(new CreateZoneCommand(Identifiers.newId(), "X", null))))
                    .isEqualTo(ErrorCode.WAREHOUSE_NOT_FOUND);
            assertThat(errorOf(() -> layout.updateZone(new UpdateZoneCommand(Identifiers.newId(), "X",
                    null, 0L)))).isEqualTo(ErrorCode.ZONE_NOT_FOUND);
        }

        private ZoneSummary zoneNamed(String name) {
            return layout.listZones(WAREHOUSE_HCM).stream().filter(z -> z.name().equals(name)).findFirst()
                    .orElseThrow();
        }
    }

    /**
     * The resource codes are a contract with the seed in {@code V20260928006000}: a code or action
     * declared here that no permission row matches could never be granted to anyone.
     */
    @Test
    @DisplayName("every declared warehouse permission exists in the seeded permission table")
    void permissionsMatchTheSeed() {
        List<PermissionCode> declared = List.of(
                PermissionCode.of("warehouse-warehouses", Action.VIEW_PAGE),
                PermissionCode.of("warehouse-warehouses", Action.READ),
                PermissionCode.of("warehouse-warehouses", Action.CREATE),
                PermissionCode.of("warehouse-warehouses", Action.UPDATE),
                PermissionCode.of("warehouse-locations", Action.VIEW_PAGE),
                PermissionCode.of("warehouse-locations", Action.READ),
                PermissionCode.of("warehouse-locations", Action.CREATE),
                PermissionCode.of("warehouse-locations", Action.UPDATE),
                PermissionCode.of("warehouse-locations", Action.DELETE));

        assertThat(declared).allSatisfy(code -> {
            assertThat(permissionCatalog.isDeclared(code)).as("declared in code: %s", code).isTrue();
            assertThat(jdbc.queryForObject("select count(*) from identity.permission where resource = ? and action = ?",
                    Integer.class, code.resource(), code.action().name()))
                    .as("seeded: %s", code).isEqualTo(1);
        });
    }
}
