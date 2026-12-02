package com.stockflow;

import com.stockflow.support.RawSql;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V20270206000120 - V20270206000150 on the real upgrade path (owner decision 2026-12-02: shipping declared by hand, no
 * carrier integration). Rows as the integration wrote them: an API_BOOKING Ahamove, a load booked through it whose
 * number is not on the load yet and has no price but whose BOOK answer carries one, a load the API priced at nothing
 * (UNAVAILABLE), one priced by its estimate over budget under an approved review, milestones the webhook wrote, a POD
 * file it sent, a custom role holding removed permissions. Afterwards: the order id is the waybill number (history
 * source API), the price is the answer's excluding VAT, UNAVAILABLE takes its vehicle type's rental price, the
 * estimate's price is kept, RETURNED is gone and PICKED_UP stays, the POD file stays with nobody as uploader, AHAMOVE
 * is a plain carrier, the integration's tables, columns and permissions are gone, the milestone permission is the two
 * roles', and every role that changed moved its version.
 */
class ManualShippingMigrationUpgradeTest {

    private static final String BEFORE = "20270206000110";
    private static final String LAST = "20270206000150";

    private static final String AHAMOVE = "00000000-0000-4000-8000-0000000a0002";
    /** The demo loads that become the Ahamove trips, read by code in {@link #seed}. */
    private static String noNumber;
    private static String unavailable;
    private static String estimated;
    private static final String BOOKING = "00000000-0000-4000-8000-0000000a0006";
    private static final String REVIEW = "00000000-0000-4000-8000-0000000a0007";
    private static final String EVENT = "00000000-0000-4000-8000-0000000a0008";
    private static final String ROLE = "00000000-0000-4000-8000-0000000a000a";

    @Test
    void theIntegrationsRowsBecomeManualShippingAndItsObjectsGo() throws Exception {
        try (var postgres = new PostgreSQLContainer<>("postgres:16-alpine")) {
            postgres.start();
            flyway(postgres, BEFORE).migrate();
            try (Connection db = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                    postgres.getPassword())) {
                seed(db);
                long managerVersion = RawSql.number(db,
                        "SELECT version FROM identity.app_role WHERE code = 'WAREHOUSE_MANAGER'");

                var result = flyway(postgres, LAST).migrate();
                assertThat(result.migrations).extracting(m -> m.version).containsExactly("20270206000120",
                        "20270206000130", "20270206000140", "20270206000150");

                assertThat(RawSql.text(db, "SELECT waybill_no || ' ' || booked_price::bigint || ' ' "
                        + "|| (booked_price_at IS NOT NULL) FROM fulfillment.dispatch_load WHERE id = ?::uuid", noNumber))
                        .as("the Ahamove order id is the number; the price is the BOOK answer's, excluding VAT")
                        .isEqualTo("AHM-777 1650000 true");
                assertThat(RawSql.text(db, "SELECT source || ' ' || new_waybill_no FROM fulfillment.waybill_change "
                        + "WHERE load_id = ?::uuid AND new_waybill_no = 'AHM-777'", noNumber)).isEqualTo("API AHM-777");
                assertThat(RawSql.text(db, """
                        SELECT (l.booked_price = round(vt.rental_price, 0)) || ' ' || (l.booked_price_at IS NOT NULL)
                          FROM fulfillment.dispatch_load l
                          JOIN fulfillment.load_plan_vehicle v ON v.id = l.load_plan_vehicle_id
                          JOIN fulfillment.vehicle_type vt ON vt.id = v.vehicle_type_id
                         WHERE l.id = ?::uuid""", unavailable))
                        .as("an API booking with no price takes its vehicle type's reference rental price")
                        .isEqualTo("true true");
                assertThat(RawSql.text(db, "SELECT booked_price::bigint FROM fulfillment.dispatch_load "
                        + "WHERE id = ?::uuid", estimated)).as("the estimate's price, excluding VAT, kept")
                        .isEqualTo("1650000");

                assertThat(RawSql.texts(db, "SELECT milestone FROM fulfillment.tracking_milestone ORDER BY milestone"))
                        .containsExactly("PICKED_UP");
                assertThat(RawSql.number(db, "SELECT count(*) FROM fulfillment.shipment_pod_file "
                        + "WHERE uploaded_by IS NULL")).as("the POD the webhook sent stays").isEqualTo(1);
                assertThat(RawSql.text(db, "SELECT code || ' ' || status FROM fulfillment.carrier WHERE id = ?::uuid",
                        AHAMOVE)).isEqualTo("AHAMOVE ACTIVE");

                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.tables
                         WHERE (table_schema, table_name) IN (('fulfillment', 'carrier_api_call'),
                               ('fulfillment', 'carrier_booking'), ('fulfillment', 'carrier_service_code'),
                               ('fulfillment', 'carrier_pickup_point'), ('fulfillment', 'carrier_event'),
                               ('fulfillment', 'delivery_outcome_import'), ('fulfillment', 'delivery_outcome_import_row'),
                               ('fulfillment', 'freight_overrun_review'),
                               ('ordering', 'delivery_failure_fee_suggestion'))""")).isZero();
                // Kept (owner decision 2026-12-02, CAR-Q13 / CAR-Q12): the quote's shipping estimate and its budget
                // parameters, the quote line's budget of one carton, and the map points of an address (Goong).
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.tables
                         WHERE (table_schema, table_name) IN (('ordering', 'quote_shipping_estimate'),
                               ('ordering', 'freight_budget_setting'), ('ordering', 'freight_budget_setting_change'))"""))
                        .isEqualTo(3);
                assertThat(RawSql.number(db, "SELECT count(*) FROM ordering.freight_budget_setting")).isEqualTo(1);
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.columns
                         WHERE (table_schema, table_name, column_name) IN (('ordering', 'quote_line',
                               'freight_budget_per_carton'), ('customer', 'address', 'latitude'),
                               ('ordering', 'customer_order', 'shipping_latitude'), ('ordering', 'quote',
                               'delivery_latitude'))""")).isEqualTo(4);
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.columns
                         WHERE table_schema IN ('fulfillment', 'ordering', 'customer')
                           AND column_name IN ('connection_type', 'api_key_sealed', 'booked_price_source',
                               'freight_budget', 'overrun_review_id', 'carrier_event_id', 'fee_suggestion_id')"""))
                        .isZero();
                assertThat(RawSql.number(db, """
                        SELECT count(*) FROM information_schema.columns WHERE table_schema = 'ordering'
                           AND table_name = 'order_line' AND column_name = 'freight_budget_per_carton'""")).isZero();

                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.permission WHERE resource IN "
                        + "('fulfillment-carrier-events', 'fulfillment-freight-overruns')"))
                        .isZero();
                assertThat(RawSql.texts(db, """
                        SELECT r.code FROM identity.role_permission rp JOIN identity.app_role r ON r.id = rp.role_id
                          JOIN identity.permission p ON p.id = rp.permission_id
                         WHERE p.code = 'fulfillment-tracking-milestones:UPDATE' ORDER BY r.code"""))
                        .containsExactly("SYSTEM_ADMIN", "WAREHOUSE_MANAGER");
                assertThat(RawSql.number(db, "SELECT count(*) FROM identity.role_permission WHERE role_id = ?::uuid",
                        ROLE)).as("the custom role keeps what still exists").isEqualTo(1);
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE id = ?::uuid", ROLE))
                        .isEqualTo(4);
                assertThat(RawSql.number(db, "SELECT version FROM identity.app_role WHERE code = 'WAREHOUSE_MANAGER'"))
                        .as("lost grants and gained one: moved twice").isEqualTo(managerVersion + 2);

                // The new rules hold for new rows.
                RawSql.refusedBy(db, "ck_tracking_milestone_kind", "a milestone only a webhook reported",
                        "INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, "
                                + "recorded_at) VALUES (gen_random_uuid(), ?::uuid, 'RETURNED', now(), now())", noNumber);
                RawSql.refusedBy(db, "ck_dispatch_load_booked_price", "a price without its time",
                        "UPDATE fulfillment.dispatch_load SET booked_price_at = NULL WHERE id = ?::uuid", noNumber);
            }
        }
    }

    private static void seed(Connection db) throws Exception {
        // The demo seed's loads (db/demo) carry real plans, shipments and users; they become the Ahamove trips.
        // Found by the seed's fixed ids (V20261222000500: md5('demo:wf05:load:' || batch)), not by code: the code
        // carries the build day ('LD-' || today - days_ago || '-' || seq), so a hard-coded date breaks at midnight.
        noNumber = demoLoad(db, "WF5-A-1");
        unavailable = demoLoad(db, "WF5-GH2-1");
        estimated = demoLoad(db, "WF5-TH5-1");
        RawSql.update(db, """
                INSERT INTO fulfillment.carrier (id, code, name, status, connection_type, webhook_enabled,
                    webhook_auth_header, webhook_auth_value_sealed, api_environment, api_account, api_key_sealed,
                    version, created_at)
                VALUES (?::uuid, 'AHAMOVE', 'Ahamove', 'ACTIVE', 'API_BOOKING', TRUE, 'apikey', 'v1:QUJDRA==',
                    'STAGING', '0900000000', 'v1:QUJDRA==', 0, now())""", AHAMOVE);
        RawSql.update(db, "SET session_replication_role = replica");
        // A load booked through the API, loading, its number not on it yet and no price recorded.
        RawSql.update(db, """
                UPDATE fulfillment.dispatch_load SET carrier_id = ?::uuid, waybill_no = NULL
                 WHERE id = ?::uuid""", AHAMOVE, noNumber);
        RawSql.update(db, """
                INSERT INTO fulfillment.carrier_booking (id, load_id, carrier_id, service_code, stops, status,
                    carrier_order_id, requested_by, requested_at, booked_at, version, created_at)
                VALUES (?::uuid, ?::uuid, ?::uuid, 'SGN-TRUCK-1000', '[{}]', 'BOOKED', 'AHM-777',
                    (SELECT booked_by FROM fulfillment.dispatch_load WHERE id = ?::uuid),
                    now() - interval '2 hour', now() - interval '2 hour', 0, now())""", BOOKING, noNumber, AHAMOVE,
                noNumber);
        RawSql.update(db, """
                INSERT INTO fulfillment.carrier_api_call (id, carrier_id, booking_id, operation, outcome, http_status,
                    response_body, duration_ms, called_at, version, created_at)
                VALUES (gen_random_uuid(), ?::uuid, ?::uuid, 'BOOK', 'OK', 200,
                    '{"order":{"_id":"AHM-777","total_price":1782000,"vat_fee":132000}}', 120,
                    now() - interval '2 hour', 0, now())""", AHAMOVE, BOOKING);
        // A trip the API priced at nothing, and one at its estimate, over budget, under an approved review.
        RawSql.update(db, """
                UPDATE fulfillment.dispatch_load SET carrier_id = ?::uuid,
                       booked_price_source = 'UNAVAILABLE', booked_price_at = booked_at, freight_budget_status = 'NONE',
                       overrun_threshold_percent = 10
                 WHERE id = ?::uuid""", AHAMOVE, unavailable);
        RawSql.update(db, """
                INSERT INTO fulfillment.freight_overrun_review (id, request_id, load_id, carrier_id, status,
                    price_excl_vat, price_source, service_code, freight_budget, budget_status, threshold_percent,
                    request_note, requested_by, requested_at, decided_by, decided_at)
                SELECT ?::uuid, gen_random_uuid(), l.id, ?::uuid, 'APPROVED', 1650000, 'CARRIER_ESTIMATE',
                    'SGN-TRUCK-1000', 1400000, 'FULL', 10, 'urgent', l.booked_by, now(),
                    (SELECT id FROM identity.app_user WHERE id <> l.booked_by ORDER BY id LIMIT 1), now()
                  FROM fulfillment.dispatch_load l WHERE l.id = ?::uuid""", REVIEW, AHAMOVE, estimated);
        RawSql.update(db, """
                UPDATE fulfillment.dispatch_load SET carrier_id = ?::uuid, booked_price = 1650000,
                       booked_price_vat = 132000, booked_price_source = 'CARRIER_ESTIMATE', booked_price_at = booked_at,
                       freight_budget = 1400000, freight_budget_status = 'FULL', overrun_threshold_percent = 10,
                       overrun_review_id = ?::uuid
                 WHERE id = ?::uuid""", AHAMOVE, REVIEW, estimated);
        // What the webhook wrote: two milestones, an event, a proof of delivery.
        RawSql.update(db, """
                INSERT INTO fulfillment.carrier_event (id, carrier_id, carrier_code, received_at, payload,
                    signature_valid, warehouse_id, load_id, result, decided_at, version, created_at, source)
                SELECT ?::uuid, ?::uuid, 'AHAMOVE', now(), '{}', TRUE, l.warehouse_id, l.id, 'APPLIED', now(), 0,
                    now(), 'WEBHOOK' FROM fulfillment.dispatch_load l WHERE l.id = ?::uuid""", EVENT, AHAMOVE, estimated);
        for (String milestone : new String[] {"PICKED_UP", "RETURNED"}) {
            RawSql.update(db, """
                    INSERT INTO fulfillment.tracking_milestone (id, load_id, milestone, carrier_reported_at, source,
                        carrier_event_id, recorded_at, version, created_at)
                    VALUES (gen_random_uuid(), ?::uuid, ?, now(), 'CARRIER_WEBHOOK', ?::uuid, now(), 0, now())""",
                    estimated, milestone, EVENT);
        }
        RawSql.update(db, """
                INSERT INTO fulfillment.shipment_pod_file (id, shipment_id, storage_key, file_name, content_type,
                    size_bytes, uploaded_by, uploaded_at, carrier_event_id, version, created_at)
                SELECT gen_random_uuid(), s.shipment_id, 'documents/pod/sim.jpg', 'pod.jpg', 'image/jpeg', 10, NULL,
                    now(), ?::uuid, 0, now()
                  FROM fulfillment.dispatch_load_shipment s WHERE s.load_id = ?::uuid LIMIT 1""", EVENT, estimated);
        RawSql.update(db, "SET session_replication_role = DEFAULT");
        // A custom role holding two removed permissions and one kept.
        RawSql.update(db, """
                INSERT INTO identity.app_role (id, code, name, is_system, data_scope, version, created_at)
                VALUES (?::uuid, 'SIM_CUSTOM', 'Sim custom', FALSE, 'WAREHOUSE', 3, now())""", ROLE);
        RawSql.update(db, """
                INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at)
                SELECT gen_random_uuid(), ?::uuid, p.id, 0, now() FROM identity.permission p
                 WHERE p.code IN ('fulfillment-carrier-events:READ', 'fulfillment-freight-overruns:READ',
                                  'fulfillment-shipments:READ')""", ROLE);
    }

    private static String demoLoad(Connection db, String batch) throws Exception {
        return RawSql.text(db,
                "SELECT id::text FROM fulfillment.dispatch_load WHERE id = md5('demo:wf05:load:' || ?)::uuid", batch);
    }

    private static Flyway flyway(PostgreSQLContainer<?> postgres, String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration", "classpath:db/demo")
                .target(target)
                .load();
    }
}
