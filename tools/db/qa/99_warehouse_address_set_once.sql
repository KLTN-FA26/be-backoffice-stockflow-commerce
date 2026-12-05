-- =============================================================================
-- Adversarial checks of the warehouse's one address, set once (owner decision 2026-12-05, kltn-docs D146;
-- V20270324000100-200), and of the PIN point source (2026-12-04):
--   - the freight origin is gone: ordering.freight_origin, freight_origin_change and their set-once function;
--   - a warehouse's point is whole or absent, from GOONG or PIN, inside Vietnam (ck_warehouse_address_geo);
--   - once a warehouse has a point its address, latitude, longitude and geo_source never change
--     (tg_warehouse_address_set_once); while it has none its text changes only with a whole point (the one-time
--     setting); every other column - name, return address, map size, utilization factor, status - stays editable;
--   - GOONG and PIN are the sources every point CHECK admits; another source, or a point with no source, is refused.
-- Each rule is attacked by the statement that breaks only it. Needs the demo seed; rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail_by(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        IF SQLERRM NOT LIKE '%' || rule || '%' THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: %', label, rule, SQLERRM;
        END IF;
        RAISE NOTICE 'ok    %  [%]', label, rule;
        RETURN;
    END;
    RAISE EXCEPTION 'FAIL  %: the database accepted it', label;
END $$;

CREATE FUNCTION pg_temp.expect_ok(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    EXECUTE stmt;
    SET CONSTRAINTS ALL IMMEDIATE;
    SET CONSTRAINTS ALL DEFERRED;
    RAISE NOTICE 'ok    %', label;
EXCEPTION WHEN OTHERS THEN
    RAISE EXCEPTION 'FAIL  %: %', label, SQLERRM;
END $$;

CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       'd99123fd-2997-4751-6bb9-e10a2e6d9949'::uuid AS hcm,
       md5('demo:history:wh:DNI')::uuid AS dni;

SELECT pg_temp.expect_true('L0 a user and both demo warehouses exist, neither with a point (D143 (4): pinned by hand)',
    (SELECT user_id IS NOT NULL FROM qa_ref)
    AND (SELECT count(*) FROM warehouse.warehouse w, qa_ref r WHERE w.id IN (r.hcm, r.dni) AND w.latitude IS NULL) = 2);

-- ---- the freight origin is gone (V20270324000200) ---------------------------------------------------------------------

SELECT pg_temp.expect_true('G1 no freight_origin, no freight_origin_change', NOT EXISTS (
    SELECT 1 FROM pg_tables WHERE schemaname = 'ordering' AND tablename IN ('freight_origin', 'freight_origin_change')));
SELECT pg_temp.expect_true('G2 no set-once function of the freight origin left behind', NOT EXISTS (
    SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
     WHERE n.nspname = 'ordering' AND p.proname = 'guard_freight_origin_set_once'));
SELECT pg_temp.expect_true('G3 the kept distances and the estimates'' origin key stay', EXISTS (
    SELECT 1 FROM pg_tables WHERE schemaname = 'ordering' AND tablename = 'freight_road_distance') AND EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema = 'ordering'
       AND table_name = 'quote_shipping_estimate' AND column_name = 'freight_origin_key'));
SELECT pg_temp.expect_true('G4 the set-once trigger is on', EXISTS (
    SELECT 1 FROM pg_trigger WHERE tgname = 'tg_warehouse_address_set_once' AND tgenabled = 'O'));

-- ---- the point's shape (ck_warehouse_address_geo) -------------------------------------------------------------------------

SELECT pg_temp.expect_fail_by('C1 half a point: a latitude alone', 'ck_warehouse_address_geo', $q$
    UPDATE warehouse.warehouse SET latitude = 10.8 WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('C2 a point with no source', 'ck_warehouse_address_geo', $q$
    UPDATE warehouse.warehouse SET latitude = 10.8, longitude = 106.65 WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('C3 a source with no point', 'ck_warehouse_address_geo', $q$
    UPDATE warehouse.warehouse SET geo_source = 'GOONG' WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('C4 a point typed by hand (another source)', 'ck_warehouse_address_geo', $q$
    UPDATE warehouse.warehouse SET latitude = 10.8, longitude = 106.65, geo_source = 'MANUAL'
     WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('C5 a point outside Vietnam (latitude)', 'ck_warehouse_address_geo', $q$
    UPDATE warehouse.warehouse SET latitude = 48.85, longitude = 106.65, geo_source = 'GOONG'
     WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('C6 a point outside Vietnam (longitude)', 'ck_warehouse_address_geo', $q$
    UPDATE warehouse.warehouse SET latitude = 10.8, longitude = 2.35, geo_source = 'GOONG'
     WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('C7 a new warehouse with half a point', 'ck_warehouse_address_geo', $q$
    INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height, version,
                                     created_at, latitude, longitude, geo_source)
    VALUES (gen_random_uuid(), 'QA', 'ACTIVE', 'QAGEO1', 'Đâu đó', 'M', 10, 10, 0, NOW(), 10.8, NULL, 'GOONG') $q$);
SELECT pg_temp.expect_ok('C8 a new warehouse with a whole Goong point', $q$
    INSERT INTO warehouse.warehouse (id, name, status, prefix, address, map_unit, map_width, map_height, version,
                                     created_at, latitude, longitude, geo_source)
    VALUES (md5('qa:wh:geo')::uuid, 'QA', 'ACTIVE', 'QAGEO2', '12 Đường Goong', 'M', 10, 10, 0, NOW(), 10.800000,
            106.650000, 'GOONG') $q$);

-- ---- a warehouse with no point: the text changes only with the point (tg_warehouse_address_set_once) ----------------

SELECT pg_temp.expect_fail_by('N1 the text alone, without a point', 'tg_warehouse_address_set_once', $q$
    UPDATE warehouse.warehouse SET address = 'Chữ khác' WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_ok('N2 every other column of a warehouse with no point', $q$
    UPDATE warehouse.warehouse SET name = name || ' QA', return_address = 'Cổng sau', map_width = map_width + 1,
           utilization_factor = 0.9, version = version + 1, last_modified_at = NOW(),
           last_modified_by = 'qa'
     WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_ok('N3 the same text written back', $q$
    UPDATE warehouse.warehouse SET address = address WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_ok('N4 the one-time setting: text and a dragged pin together', $q$
    UPDATE warehouse.warehouse SET address = 'Lô C5, KCN Nhơn Trạch 2', latitude = 10.765000, longitude = 106.917000,
           geo_source = 'PIN'
     WHERE id = (SELECT dni FROM qa_ref) $q$);

-- ---- a warehouse with a point: nothing of the address moves -------------------------------------------------------------

SELECT pg_temp.expect_fail_by('S1 the latitude moved', 'tg_warehouse_address_set_once', $q$
    UPDATE warehouse.warehouse SET latitude = 10.8 WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S2 the longitude moved', 'tg_warehouse_address_set_once', $q$
    UPDATE warehouse.warehouse SET longitude = 106.65 WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S3 the text rewritten', 'tg_warehouse_address_set_once', $q$
    UPDATE warehouse.warehouse SET address = 'Kho khác' WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S4 the source swapped', 'tg_warehouse_address_set_once', $q$
    UPDATE warehouse.warehouse SET geo_source = 'GOONG' WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S5 the point cleared (whole)', 'tg_warehouse_address_set_once', $q$
    UPDATE warehouse.warehouse SET latitude = NULL, longitude = NULL, geo_source = NULL
     WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S6 a set point of a new warehouse moved', 'tg_warehouse_address_set_once', $q$
    UPDATE warehouse.warehouse SET latitude = 10.9 WHERE id = md5('qa:wh:geo')::uuid $q$);
SELECT pg_temp.expect_ok('S7 every other column of a warehouse with a point', $q$
    UPDATE warehouse.warehouse SET name = 'Kho Đồng Nai QA', return_address = NULL, map_height = map_height + 1,
           utilization_factor = 0.85, version = version + 1, last_modified_at = NOW(),
           last_modified_by = 'qa'
     WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_ok('S8 the same address and point written back', $q$
    UPDATE warehouse.warehouse SET address = address, latitude = latitude, longitude = longitude,
           geo_source = geo_source
     WHERE id = (SELECT dni FROM qa_ref) $q$);
SELECT pg_temp.expect_true('S9 the point is what was set once', EXISTS (
    SELECT 1 FROM warehouse.warehouse w, qa_ref r WHERE w.id = r.dni AND w.latitude = 10.765 AND w.longitude = 106.917
       AND w.geo_source = 'PIN' AND w.address = 'Lô C5, KCN Nhơn Trạch 2'));
SELECT pg_temp.expect_fail_by('S10 prefix and map unit still never change (tg_warehouse_immutable)',
    'prefix', $q$
    UPDATE warehouse.warehouse SET prefix = 'DNX' WHERE id = (SELECT dni FROM qa_ref) $q$);

-- ---- the sources other points may have ------------------------------------------------------------------------------------

SELECT pg_temp.expect_ok('P3 an address from a dragged pin', $q$
    UPDATE customer.address SET latitude = 21.180561, longitude = 105.762390, geo_source = 'PIN'
     WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail_by('P4 an address point from another source', 'ck_address_geo', $q$
    UPDATE customer.address SET geo_source = 'MANUAL' WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail_by('P5 an address point with no source (a NULL IN (...) must not pass)', 'ck_address_geo', $q$
    UPDATE customer.address SET geo_source = NULL WHERE id = (SELECT id FROM customer.address ORDER BY id LIMIT 1) $q$);

SELECT pg_temp.expect_ok('P6 an order shipping to a dragged pin', $q$
    UPDATE ordering.customer_order
       SET shipping_latitude = 10.776889, shipping_longitude = 106.700806, shipping_geo_source = 'PIN'
     WHERE id = (SELECT id FROM ordering.customer_order WHERE first_labeled_at IS NULL ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail_by('P7 an order shipping point with no source', 'ck_customer_order_shipping_geo', $q$
    UPDATE ordering.customer_order SET shipping_geo_source = NULL
     WHERE id = (SELECT id FROM ordering.customer_order WHERE first_labeled_at IS NULL ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail_by('P8 an order billing point from another source', 'ck_customer_order_billing_geo', $q$
    UPDATE ordering.customer_order
       SET billing_latitude = 10.776889, billing_longitude = 106.700806, billing_geo_source = 'GOOGLE'
     WHERE id = (SELECT id FROM ordering.customer_order WHERE first_labeled_at IS NULL ORDER BY id LIMIT 1) $q$);

SELECT pg_temp.expect_ok('P9 an address change to a dragged pin', $q$
    INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name, new_phone, new_line1,
           new_ward_code, new_ward_name, new_province_code, new_province_name, new_country_code, changed_by,
           changed_at, new_latitude, new_longitude, new_geo_source)
    SELECT gen_random_uuid(), o.id, o.status, 'Kho', '0901234567', 'Lô CN3', '10507', 'Quang Minh', '01', 'Hà Nội',
           'VN', (SELECT user_id FROM qa_ref), NOW(), 21.180561, 105.762390, 'PIN'
      FROM ordering.customer_order o ORDER BY o.id LIMIT 1 $q$);
SELECT pg_temp.expect_fail_by('P10 an address change point with no source', 'ck_order_address_change_new_geo', $q$
    INSERT INTO ordering.order_address_change (id, order_id, order_status, new_recipient_name, new_phone, new_line1,
           new_ward_code, new_ward_name, new_province_code, new_province_name, new_country_code, changed_by,
           changed_at, new_latitude, new_longitude)
    SELECT gen_random_uuid(), o.id, o.status, 'Kho', '0901234567', 'Lô CN3', '10507', 'Quang Minh', '01', 'Hà Nội',
           'VN', (SELECT user_id FROM qa_ref), NOW(), 21.180561, 105.762390
      FROM ordering.customer_order o ORDER BY o.id LIMIT 1 $q$);

SELECT pg_temp.expect_ok('P11 a quote delivering to a dragged pin', $q$
    UPDATE ordering.quote
       SET delivery_recipient_name = 'Kho', delivery_phone = '0901234567', delivery_line1 = 'Lô CN3',
           delivery_ward_code = '10507', delivery_ward_name = 'Quang Minh', delivery_province_code = '01',
           delivery_province_name = 'Hà Nội', delivery_country_code = 'VN',
           delivery_latitude = 21.180561, delivery_longitude = 105.762390, delivery_geo_source = 'PIN'
     WHERE id = (SELECT id FROM ordering.quote ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_fail_by('P12 a quote delivery point with no source', 'ck_quote_delivery_geo', $q$
    UPDATE ordering.quote SET delivery_geo_source = NULL WHERE id = (SELECT id FROM ordering.quote ORDER BY id LIMIT 1) $q$);

ROLLBACK;
\echo 'PASS 99_warehouse_address_set_once'
