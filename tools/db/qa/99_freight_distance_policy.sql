-- =============================================================================
-- Adversarial checks of the shipping fee by distance band x m3 (pricing plan 2026-12-03 section 2; migration
-- ordering_freight_distance_policy):
--   - version 1 is seeded with the plan's figures (A [0, 10], B (10, 20], C (20, ...) + 4,000/km; minimum 50,000;
--     step 1,000) and is the only version written without an author and a reason;
--   - a band: 1..10, a code of capital letters or digits, one decimal km up to 2,000, ending after it starts, the first
--     from 0, whole VND amounts, a per-km rate only on an open band;
--   - across a version's bands (deferred to the commit): at least one, numbered 1..n, from 0, each starting where the
--     previous ended, only the last open;
--   - versions and bands are append-only (the versions are the change log);
--   - a departure point is a Goong point inside Vietnam for a warehouse that exists; a kept road distance is one per
--     point pair, 0..3,000 km, from Goong.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs a user and the
-- HCM warehouse. Rolled back at the end.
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

-- A version (number n, id from its label) and its bands, as one statement: (band_no, code, from, to, extra-km rate).
CREATE FUNCTION pg_temp.policy_version(label TEXT, n INTEGER, bands TEXT) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format($f$
        WITH p AS (
            INSERT INTO ordering.freight_distance_policy (id, version_no, minimum_fee, rounding_step, note, saved_by)
            SELECT md5('qa:fdp:' || %L)::uuid, %s, 50000, 1000, 'qa', (SELECT id FROM identity.app_user ORDER BY id LIMIT 1)
            RETURNING id)
        INSERT INTO ordering.freight_distance_band (id, policy_id, band_no, code, from_km, to_km, drop_fee,
                                                    price_per_m3, price_per_extra_km)
        SELECT gen_random_uuid(), p.id, b.no, b.code, b.from_km, b.to_km, 30000, 120000, b.extra
          FROM p, (VALUES %s) b(no, code, from_km, to_km, extra) $f$, label, n, bands)
$$;

CREATE TEMP TABLE qa_ref ON COMMIT DROP AS
SELECT (SELECT id FROM identity.app_user ORDER BY id LIMIT 1) AS user_id,
       (SELECT id FROM warehouse.warehouse WHERE prefix = 'HCM') AS warehouse_id,
       (SELECT coalesce(max(version_no), 0) FROM ordering.freight_distance_policy) AS top;

SELECT pg_temp.expect_true('D0 a user and the HCM warehouse exist',
    (SELECT user_id IS NOT NULL AND warehouse_id IS NOT NULL FROM qa_ref));

-- ---- the seed ---------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('D1 version 1 is seeded with the plan''s figures',
    EXISTS (SELECT 1 FROM ordering.freight_distance_policy
             WHERE id = md5('freight-distance-policy:1')::uuid AND version_no = 1 AND minimum_fee = 50000
               AND rounding_step = 1000)
    AND (SELECT string_agg(format('%s:%s-%s:%s/%s/%s', code, from_km, coalesce(to_km::text, '_'), drop_fee::bigint,
                                  price_per_m3::bigint, coalesce(price_per_extra_km::bigint::text, '_')), ' '
                           ORDER BY band_no)
           FROM ordering.freight_distance_band WHERE policy_id = md5('freight-distance-policy:1')::uuid)
        = 'A:0.0-10.0:30000/120000/_ B:10.0-20.0:50000/150000/_ C:20.0-_:80000/180000/4000');

-- ---- one band ---------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail_by('B1 band number 11', 'ck_freight_distance_band_no',
    pg_temp.policy_version('b1', (SELECT top FROM qa_ref) + 1, $v$ (11, 'A', 0, NULL::numeric, NULL::numeric) $v$));
SELECT pg_temp.expect_fail_by('B2 a lower-case code', 'ck_freight_distance_band_code',
    pg_temp.policy_version('b2', (SELECT top FROM qa_ref) + 1, $v$ (1, 'a', 0, NULL::numeric, NULL::numeric) $v$));
SELECT pg_temp.expect_fail_by('B3 a band ending where it starts', 'ck_freight_distance_band_range',
    pg_temp.policy_version('b3', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, 0::numeric, NULL::numeric), (2, 'B', 0, NULL, NULL) $v$));
SELECT pg_temp.expect_fail_by('B4 a band ending beyond 2,000 km', 'ck_freight_distance_band_range',
    pg_temp.policy_version('b4', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, 2000.1::numeric, NULL::numeric), (2, 'B', 2000.1, NULL, NULL) $v$));
SELECT pg_temp.expect_fail_by('B5 the first band not from 0', 'ck_freight_distance_band_first',
    pg_temp.policy_version('b5', (SELECT top FROM qa_ref) + 1, $v$ (1, 'A', 5, NULL::numeric, NULL::numeric) $v$));
SELECT pg_temp.expect_fail_by('B6 a per-km rate on a closed band', 'ck_freight_distance_band_extra_km',
    pg_temp.policy_version('b6', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, 10::numeric, 4000::numeric), (2, 'B', 10, NULL, NULL) $v$));
SELECT pg_temp.expect_fail_by('B7 a code twice in one version', 'uk_freight_distance_band_code',
    pg_temp.policy_version('b7', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, 10::numeric, NULL::numeric), (2, 'A', 10, NULL, NULL) $v$));
SELECT pg_temp.expect_fail_by('B8 a drop fee in part dong', 'ck_freight_distance_band_amounts', $q$
    WITH p AS (INSERT INTO ordering.freight_distance_policy (id, version_no, minimum_fee, rounding_step, note, saved_by)
               SELECT gen_random_uuid(), top + 1, 0, 1, 'qa', user_id FROM qa_ref RETURNING id)
    INSERT INTO ordering.freight_distance_band (id, policy_id, band_no, code, from_km, to_km, drop_fee, price_per_m3)
    SELECT gen_random_uuid(), p.id, 1, 'A', 0, NULL, 0.5, 1 FROM p $q$);

-- ---- one version ------------------------------------------------------------------------------------------------------

SELECT pg_temp.expect_fail_by('V1 a version with no band', 'ck_freight_distance_policy_bands', $q$
    INSERT INTO ordering.freight_distance_policy (id, version_no, minimum_fee, rounding_step, note, saved_by)
    SELECT gen_random_uuid(), top + 1, 0, 1, 'qa', user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('V2 a gap between bands', 'ck_freight_distance_policy_bands',
    pg_temp.policy_version('v2', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, 10::numeric, NULL::numeric), (2, 'B', 12, NULL, NULL) $v$));
SELECT pg_temp.expect_fail_by('V3 overlapping bands', 'ck_freight_distance_policy_bands',
    pg_temp.policy_version('v3', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, 10::numeric, NULL::numeric), (2, 'B', 8, NULL, NULL) $v$));
SELECT pg_temp.expect_fail_by('V4 an open band before the last', 'ck_freight_distance_policy_bands',
    pg_temp.policy_version('v4', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, NULL::numeric, NULL::numeric), (2, 'B', 10, 20, NULL) $v$));
SELECT pg_temp.expect_fail_by('V5 a closed last band', 'ck_freight_distance_policy_bands',
    pg_temp.policy_version('v5', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, 10::numeric, NULL::numeric), (2, 'B', 10, 20, NULL) $v$));
SELECT pg_temp.expect_fail_by('V6 bands numbered 1, 3', 'ck_freight_distance_policy_bands',
    pg_temp.policy_version('v6', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'A', 0, 10::numeric, NULL::numeric), (3, 'B', 10, NULL, NULL) $v$));
SELECT pg_temp.expect_fail_by('V7 a version saved by nobody', 'ck_freight_distance_policy_author', $q$
    INSERT INTO ordering.freight_distance_policy (id, version_no, minimum_fee, rounding_step, note)
    SELECT gen_random_uuid(), top + 1, 0, 1, 'qa' FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('V8 a version saved with no reason', 'ck_freight_distance_policy_author', $q$
    INSERT INTO ordering.freight_distance_policy (id, version_no, minimum_fee, rounding_step, saved_by)
    SELECT gen_random_uuid(), top + 1, 0, 1, user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('V9 a version number taken', 'uk_freight_distance_policy_version',
    pg_temp.policy_version('v9', 1, $v$ (1, 'A', 0, NULL::numeric, NULL::numeric) $v$));
SELECT pg_temp.expect_fail_by('V10 a rounding step of 0', 'ck_freight_distance_policy_rounding', $q$
    INSERT INTO ordering.freight_distance_policy (id, version_no, minimum_fee, rounding_step, note, saved_by)
    SELECT gen_random_uuid(), top + 1, 0, 0, 'qa', user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('V11 a minimum in part dong', 'ck_freight_distance_policy_minimum', $q$
    INSERT INTO ordering.freight_distance_policy (id, version_no, minimum_fee, rounding_step, note, saved_by)
    SELECT gen_random_uuid(), top + 1, 0.5, 1, 'qa', user_id FROM qa_ref $q$);
SELECT pg_temp.expect_ok('V12 a well-formed version, one band per statement row, judged at the commit',
    pg_temp.policy_version('v12', (SELECT top FROM qa_ref) + 1,
        $v$ (1, 'N', 0, 15.5::numeric, NULL::numeric), (2, 'F', 15.5, NULL, 3000) $v$));
SELECT pg_temp.expect_fail_by('V13 a band added to a saved version, leaving a gap', 'ck_freight_distance_policy_bands', $q$
    INSERT INTO ordering.freight_distance_band (id, policy_id, band_no, code, from_km, to_km, drop_fee, price_per_m3)
    VALUES (gen_random_uuid(), md5('qa:fdp:v12')::uuid, 3, 'X', 99, NULL, 1, 1) $q$);
SELECT pg_temp.expect_fail_by('V14 a version updated', 'append-only', $q$
    UPDATE ordering.freight_distance_policy SET minimum_fee = 1 WHERE id = md5('qa:fdp:v12')::uuid $q$);
SELECT pg_temp.expect_fail_by('V15 a band updated', 'append-only', $q$
    UPDATE ordering.freight_distance_band SET drop_fee = 1 WHERE policy_id = md5('qa:fdp:v12')::uuid $q$);
SELECT pg_temp.expect_fail_by('V16 a version deleted', 'append-only', $q$
    DELETE FROM ordering.freight_distance_policy WHERE id = md5('freight-distance-policy:1')::uuid $q$);

-- ---- departure points and kept distances ------------------------------------------------------------------------------

SELECT pg_temp.expect_fail_by('O1 a departure point outside Vietnam', 'ck_freight_origin_geo', $q$
    INSERT INTO ordering.freight_origin (warehouse_id, latitude, longitude, geo_source, updated_by)
    SELECT warehouse_id, 48.85, 2.35, 'GOONG', user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('O2 a departure point typed by hand', 'ck_freight_origin_geo', $q$
    INSERT INTO ordering.freight_origin (warehouse_id, latitude, longitude, geo_source, updated_by)
    SELECT warehouse_id, 10.8, 106.65, 'MANUAL', user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('O3 a warehouse that does not exist', 'fk_freight_origin_warehouse', $q$
    INSERT INTO ordering.freight_origin (warehouse_id, latitude, longitude, geo_source, updated_by)
    SELECT gen_random_uuid(), 10.8, 106.65, 'GOONG', user_id FROM qa_ref $q$);
SELECT pg_temp.expect_fail_by('O4 a blank address', 'ck_freight_origin_address', $q$
    INSERT INTO ordering.freight_origin (warehouse_id, address, latitude, longitude, geo_source, updated_by)
    SELECT warehouse_id, '  ', 10.8, 106.65, 'GOONG', user_id FROM qa_ref $q$);
SELECT pg_temp.expect_ok('O5 a Goong point for the HCM warehouse', $q$
    DELETE FROM ordering.freight_origin WHERE warehouse_id = (SELECT warehouse_id FROM qa_ref);
    INSERT INTO ordering.freight_origin (warehouse_id, address, latitude, longitude, geo_source, updated_by)
    SELECT warehouse_id, 'Kho HCM', 10.8, 106.65, 'GOONG', user_id FROM qa_ref $q$);

SELECT pg_temp.expect_ok('R1 a kept distance', $q$
    INSERT INTO ordering.freight_road_distance (id, origin_latitude, origin_longitude, destination_latitude,
                                                destination_longitude, distance_m, source, fetched_at)
    VALUES (gen_random_uuid(), 10.8, 106.65, 10.776889, 106.700806, 14000, 'GOONG', NOW()) $q$);
SELECT pg_temp.expect_fail_by('R2 the same pair twice', 'uk_freight_road_distance_pair', $q$
    INSERT INTO ordering.freight_road_distance (id, origin_latitude, origin_longitude, destination_latitude,
                                                destination_longitude, distance_m, source, fetched_at)
    VALUES (gen_random_uuid(), 10.800000, 106.650000, 10.776889, 106.700806, 15000, 'GOONG', NOW()) $q$);
SELECT pg_temp.expect_fail_by('R3 a distance beyond 3,000 km', 'ck_freight_road_distance_m', $q$
    INSERT INTO ordering.freight_road_distance (id, origin_latitude, origin_longitude, destination_latitude,
                                                destination_longitude, distance_m, source, fetched_at)
    VALUES (gen_random_uuid(), 10.8, 106.65, 21.0, 105.8, 3000001, 'GOONG', NOW()) $q$);
SELECT pg_temp.expect_fail_by('R4 a distance from another source', 'ck_freight_road_distance_source', $q$
    INSERT INTO ordering.freight_road_distance (id, origin_latitude, origin_longitude, destination_latitude,
                                                destination_longitude, distance_m, source, fetched_at)
    VALUES (gen_random_uuid(), 10.8, 106.65, 21.0, 105.8, 1, 'OSRM', NOW()) $q$);
SELECT pg_temp.expect_fail_by('R5 a point outside Vietnam', 'ck_freight_road_distance_points', $q$
    INSERT INTO ordering.freight_road_distance (id, origin_latitude, origin_longitude, destination_latitude,
                                                destination_longitude, distance_m, source, fetched_at)
    VALUES (gen_random_uuid(), 10.8, 106.65, 48.85, 2.35, 1, 'GOONG', NOW()) $q$);

ROLLBACK;
