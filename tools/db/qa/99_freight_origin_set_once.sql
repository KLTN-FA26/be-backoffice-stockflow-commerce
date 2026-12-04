-- =============================================================================
-- Adversarial checks of the freight origin set once and of the PIN point source (owner decision 2026-12-04;
-- V20270315000100-300):
--   - the demo warehouses' approximate points and the seed's history rows of them are gone (the one-time reset), and
--     the change log is append-only again;
--   - a freight origin's address, latitude, longitude and geo_source are never updated (tg_freight_origin_set_once);
--     other columns may be; a DELETE then INSERT (a migration's reset) passes;
--   - the reset's predicate spares a point set by hand;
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

SELECT pg_temp.expect_true('L0 a user and both demo warehouses exist',
    (SELECT user_id IS NOT NULL FROM qa_ref)
    AND (SELECT count(*) FROM warehouse.warehouse w, qa_ref r WHERE w.id IN (r.hcm, r.dni)) = 2);

-- ---- the one-time reset (V20270315000300) ------------------------------------------------------------------------------

SELECT pg_temp.expect_true('R0 the demo warehouses have no freight origin: the approximate points are gone',
    NOT EXISTS (SELECT 1 FROM ordering.freight_origin o, qa_ref r WHERE o.warehouse_id IN (r.hcm, r.dni)));
SELECT pg_temp.expect_true('R0b the seed''s history rows of those points are gone too: the log starts with the real set',
    NOT EXISTS (SELECT 1 FROM ordering.freight_origin_change c, qa_ref r WHERE c.warehouse_id IN (r.hcm, r.dni)));
SELECT pg_temp.expect_true('R0c the change log is append-only again after the reset',
    EXISTS (SELECT 1 FROM pg_trigger WHERE tgname = 'tg_freight_origin_change_append_only' AND tgenabled = 'O'));

-- The reset's own statement, run again over a point the owner set by hand (same warehouse, his point): it stays.
SELECT pg_temp.expect_ok('R1 the owner sets the HCM warehouse''s point', $q$
    INSERT INTO ordering.freight_origin (warehouse_id, address, latitude, longitude, geo_source, updated_by)
    SELECT hcm, '12 Đường Demo, Phường Tân Thuận, TP. Hồ Chí Minh', 10.753512, 106.728841, 'PIN', user_id
      FROM qa_ref $q$);
SELECT pg_temp.expect_ok('R2 the reset''s DELETE again', $q$
    DELETE FROM ordering.freight_origin o
     USING (VALUES ('d99123fd-2997-4751-6bb9-e10a2e6d9949'::uuid,
                    '12 Đường Demo, Phường Tân Thuận, TP. Hồ Chí Minh', 10.753000, 106.729000),
                   (md5('demo:history:wh:DNI')::uuid,
                    'Lô C5, KCN Nhơn Trạch 2, Xã Nhơn Trạch, Tỉnh Đồng Nai', 10.765000, 106.917000))
           AS seed (warehouse_id, address, latitude, longitude)
     WHERE o.warehouse_id = seed.warehouse_id AND o.created_by = 'flyway' AND o.geo_source = 'GOONG'
       AND o.address = seed.address AND o.latitude = seed.latitude AND o.longitude = seed.longitude $q$);
SELECT pg_temp.expect_true('R3 a point set by hand is not wiped by the reset',
    EXISTS (SELECT 1 FROM ordering.freight_origin o, qa_ref r WHERE o.warehouse_id = r.hcm AND o.geo_source = 'PIN'));

-- ---- set once (tg_freight_origin_set_once) -------------------------------------------------------------------------------

SELECT pg_temp.expect_fail_by('S1 the latitude moved', 'tg_freight_origin_set_once', $q$
    UPDATE ordering.freight_origin SET latitude = 10.8 WHERE warehouse_id = (SELECT hcm FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S2 the longitude moved', 'tg_freight_origin_set_once', $q$
    UPDATE ordering.freight_origin SET longitude = 106.65 WHERE warehouse_id = (SELECT hcm FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S3 the address rewritten', 'tg_freight_origin_set_once', $q$
    UPDATE ordering.freight_origin SET address = 'Kho khác' WHERE warehouse_id = (SELECT hcm FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S4 the address cleared', 'tg_freight_origin_set_once', $q$
    UPDATE ordering.freight_origin SET address = NULL WHERE warehouse_id = (SELECT hcm FROM qa_ref) $q$);
SELECT pg_temp.expect_fail_by('S5 the source swapped', 'tg_freight_origin_set_once', $q$
    UPDATE ordering.freight_origin SET geo_source = 'GOONG' WHERE warehouse_id = (SELECT hcm FROM qa_ref) $q$);
SELECT pg_temp.expect_ok('S6 a write that leaves the point alone (version, audit columns)', $q$
    UPDATE ordering.freight_origin SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'qa'
     WHERE warehouse_id = (SELECT hcm FROM qa_ref) $q$);
SELECT pg_temp.expect_ok('S7 a migration''s reset: DELETE, then INSERT the new point', $q$
    DELETE FROM ordering.freight_origin WHERE warehouse_id = (SELECT hcm FROM qa_ref);
    INSERT INTO ordering.freight_origin (warehouse_id, address, latitude, longitude, geo_source, updated_by)
    SELECT hcm, 'Kho HCM', 10.76, 106.73, 'GOONG', user_id FROM qa_ref $q$);

-- ---- the sources a point may have --------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail_by('P1 a freight origin from another source', 'ck_freight_origin_geo', $q$
    INSERT INTO ordering.freight_origin (warehouse_id, latitude, longitude, geo_source, updated_by)
    SELECT dni, 10.76, 106.92, 'MANUAL', user_id FROM qa_ref $q$);
SELECT pg_temp.expect_ok('P2 a freight origin from a dragged pin', $q$
    INSERT INTO ordering.freight_origin (warehouse_id, latitude, longitude, geo_source, updated_by)
    SELECT dni, 10.76, 106.92, 'PIN', user_id FROM qa_ref $q$);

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
\echo 'PASS 99_freight_origin_set_once'
