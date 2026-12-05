package com.stockflow;

import com.stockflow.common.domain.GeoPoint;
import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270322000100-200 on the real upgrade path (D146): the freight origin merged into the warehouse's one address, over
 * rows written before - a warehouse with an origin and its Goong text, one whose origin has no text, one with none -
 * and a road distance kept for the first one's point.
 *
 * <p>What must hold, because no sent, signed or still unsent fee may change: the point is copied to the digit, so the
 * origin key an estimate kept ({@code lat,lng} at 6 decimals, as {@code FreightDistanceService.originKey} writes it) is
 * the same string read from the warehouse, and the kept distance is found again by the same pair; nothing else of a
 * warehouse changes but its address text, its version and its point; the two origin tables are gone; and from then on
 * the address is set once.</p>
 */
class WarehouseAddressMergeMigrationUpgradeTest {

    private static final String BEFORE = "20270319000200";
    private static final String POINT = "20270322000100";
    private static final String DROP = "20270322000200";

    private static final UUID USER = UUID.fromString("0190a000-0000-7000-8000-00000000d146");
    private static final UUID WITH_TEXT = UUID.fromString("0190a000-0000-7000-8000-00000000d001");
    private static final UUID WITHOUT_TEXT = UUID.fromString("0190a000-0000-7000-8000-00000000d002");
    private static final UUID NONE = UUID.fromString("0190a000-0000-7000-8000-00000000d003");

    @Test
    void theOriginBecomesTheWarehousesAddressToTheDigitAndIsThenSetOnce() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                RawSql.update(db, "INSERT INTO identity.app_user (id, username, email, password_hash, status, version, "
                        + "created_at) VALUES (?, 'd146qa', 'd146qa@example.com', '!x', 'ACTIVE', 0, NOW())", USER);
                warehouse(db, WITH_TEXT, "UPBDG", "Số 8 Đường số 6, KCN Sóng Thần 1", 2);
                warehouse(db, WITHOUT_TEXT, "UPDNI", "Lô C5, KCN Nhơn Trạch 2", 0);
                warehouse(db, NONE, "UPHCM", "Số nhà 10, Phường Thủ Dầu Một", 5);
                RawSql.update(db, "INSERT INTO ordering.freight_origin (warehouse_id, address, latitude, longitude, "
                        + "geo_source, updated_by) VALUES (?, 'VSIP II-A, Tân Uyên, Bình Dương', 11.103512, "
                        + "106.728841, 'PIN', ?), (?, NULL, 10.765000, 106.917000, 'GOONG', ?)",
                        WITH_TEXT, USER, WITHOUT_TEXT, USER);
                RawSql.update(db, "INSERT INTO ordering.freight_origin_change (id, warehouse_id, latitude_after, "
                        + "longitude_after, changed_by, changed_at) VALUES (gen_random_uuid(), ?, 11.103512, "
                        + "106.728841, ?, NOW())", WITH_TEXT, USER);
                RawSql.update(db, "INSERT INTO ordering.freight_road_distance (id, origin_latitude, origin_longitude, "
                        + "destination_latitude, destination_longitude, distance_m, source, fetched_at) VALUES "
                        + "(gen_random_uuid(), 11.103512, 106.728841, 10.776889, 106.700806, 31400, 'GOONG', NOW())");
                String keyBefore = originKey(db, "SELECT latitude::text, longitude::text FROM ordering.freight_origin "
                        + "WHERE warehouse_id = ?", WITH_TEXT);
                String unchangedBefore = rest(db);

                var result = flyway(postgres, DROP).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly(POINT, DROP);

                assertThat(row(db, WITH_TEXT)).as("the origin's Goong text and point replace the catalogue text")
                        .isEqualTo("VSIP II-A, Tân Uyên, Bình Dương|11.103512|106.728841|PIN|3");
                assertThat(row(db, WITHOUT_TEXT)).as("an origin with no text: the catalogue text stays, the point comes")
                        .isEqualTo("Lô C5, KCN Nhơn Trạch 2|10.765000|106.917000|GOONG|1");
                assertThat(row(db, NONE)).as("no origin: nothing changes, the address waits to be set once")
                        .isEqualTo("Số nhà 10, Phường Thủ Dầu Một||||5");
                assertThat(rest(db)).as("name, return address, map, factor, status untouched").isEqualTo(unchangedBefore);

                // No unsent estimate goes stale: the same key, read from the warehouse now.
                assertThat(originKey(db, "SELECT latitude::text, longitude::text FROM warehouse.warehouse WHERE id = ?",
                        WITH_TEXT)).isEqualTo(keyBefore).isEqualTo("11.103512,106.728841");
                // And the road distance kept for that point is found by the warehouse's point (findPair's equality).
                assertThat(RawSql.number(db, "SELECT d.distance_m FROM ordering.freight_road_distance d "
                        + "JOIN warehouse.warehouse w ON w.latitude = d.origin_latitude "
                        + "AND w.longitude = d.origin_longitude WHERE w.id = ? AND d.destination_latitude = 10.776889 "
                        + "AND d.destination_longitude = 106.700806", WITH_TEXT)).isEqualTo(31400L);

                assertThat(RawSql.number(db, "SELECT count(*) FROM pg_tables WHERE schemaname = 'ordering' AND "
                        + "tablename IN ('freight_origin', 'freight_origin_change')")).isZero();
                assertThat(RawSql.number(db, "SELECT count(*) FROM pg_proc WHERE proname = "
                        + "'guard_freight_origin_set_once'")).isZero();

                // From now on the address is set once.
                RawSql.refusedBy(db, "tg_warehouse_address_set_once", "a set point never moves",
                        "UPDATE warehouse.warehouse SET latitude = 11.2 WHERE id = ?", WITH_TEXT);
                RawSql.refusedBy(db, "tg_warehouse_address_set_once", "nor its text",
                        "UPDATE warehouse.warehouse SET address = 'Khác' WHERE id = ?", WITHOUT_TEXT);
                RawSql.refusedBy(db, "tg_warehouse_address_set_once", "no text alone on one with no point",
                        "UPDATE warehouse.warehouse SET address = 'Khác' WHERE id = ?", NONE);
                RawSql.update(db, "UPDATE warehouse.warehouse SET name = 'Kho Bình Dương', utilization_factor = 0.8, "
                        + "status = 'INACTIVE' WHERE id = ?", WITH_TEXT);
                RawSql.update(db, "UPDATE warehouse.warehouse SET address = '10 Đường Goong', latitude = 10.98, "
                        + "longitude = 106.65, geo_source = 'GOONG' WHERE id = ?", NONE);
                RawSql.refusedBy(db, "tg_warehouse_address_set_once", "once",
                        "UPDATE warehouse.warehouse SET latitude = 10.99 WHERE id = ?", NONE);
            }
        }
    }

    private static void warehouse(Connection db, UUID id, String prefix, String address, long version)
            throws SQLException {
        RawSql.update(db, "INSERT INTO warehouse.warehouse (id, name, status, prefix, address, return_address, "
                + "map_unit, map_width, map_height, utilization_factor, version, created_at) VALUES (?, ?, 'ACTIVE', ?, "
                + "?, 'Cổng sau', 'M', 40, 25, 0.9, ?, NOW())", id, "Kho " + prefix, prefix, address, version);
    }

    /** Address, point and version of a warehouse, as text. */
    private static String row(Connection db, UUID id) throws SQLException {
        return RawSql.text(db, "SELECT concat_ws('|', address, coalesce(latitude::text, ''), "
                + "coalesce(longitude::text, ''), coalesce(geo_source, ''), version) FROM warehouse.warehouse "
                + "WHERE id = ?", id);
    }

    /** Everything else of the three warehouses, which the merge must not touch. */
    private static String rest(Connection db) throws SQLException {
        return String.join("\n", RawSql.texts(db, "SELECT concat_ws('|', prefix, name, return_address, map_unit, "
                + "map_width, map_height, utilization_factor, status, created_at) FROM warehouse.warehouse "
                + "WHERE prefix LIKE 'UP%' ORDER BY prefix"));
    }

    /** {@code FreightDistanceService.originKey}'s formatting of a point read with {@code sql}. */
    private static String originKey(Connection db, String sql, UUID id) throws SQLException {
        String pair = RawSql.text(db, "SELECT lat || ',' || lng FROM (" + sql.replace("latitude::text",
                "latitude::text AS lat").replace("longitude::text", "longitude::text AS lng") + ") p", id);
        String[] parts = pair.split(",");
        return new BigDecimal(parts[0]).setScale(GeoPoint.SCALE, RoundingMode.HALF_UP).toPlainString() + ","
                + new BigDecimal(parts[1]).setScale(GeoPoint.SCALE, RoundingMode.HALF_UP).toPlainString();
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }
}
