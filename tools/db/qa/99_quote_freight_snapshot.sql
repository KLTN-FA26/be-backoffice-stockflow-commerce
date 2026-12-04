-- =============================================================================
-- Adversarial checks of the shipping fee by distance kept on a quote's budget estimate (pricing plan 2026-12-03
-- section 2; migration ordering_quote_freight_snapshot):
--   - the policy and the version priced under are one foreign key: a number that is not the id's version is refused;
--   - only a BUDGET row prices by distance, and it names the version whenever it says anything;
--   - a status from the list; priced (ROAD, BAND_BY_HAND) has the band, the batches and the fee, else none of them;
--     a km exactly on ROAD;
--   - figures: km 0 or more, the fee whole VND, a band code of capitals or digits, one batch per planned batch.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule). Needs the demo seed's
-- WF-02 customer, the HCM warehouse, a user and the seeded policy version 1. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
ALTER TABLE ordering.quote ALTER COLUMN legacy_no_project SET DEFAULT true;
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

SELECT pg_temp.expect_true('F0 the WF-02 customer, the HCM warehouse, a user and policy version 1 exist',
    EXISTS (SELECT 1 FROM customer.customer WHERE id = 'c0000000-0000-4000-8000-000000000001')
    AND EXISTS (SELECT 1 FROM warehouse.warehouse WHERE id = md5('demo:wh:HCM')::uuid)
    AND EXISTS (SELECT 1 FROM identity.app_user)
    AND EXISTS (SELECT 1 FROM ordering.freight_distance_policy
                 WHERE id = md5('freight-distance-policy:1')::uuid AND version_no = 1));

INSERT INTO ordering.quote (id, quote_number, request_id, customer_id, status, valid_until)
VALUES (md5('qa:qfs:quote')::uuid, 'QT-QA-QFS', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days');

-- A budget estimate row of 2 planned batches with the freight columns given (SQL text, NULL for none).
CREATE FUNCTION pg_temp.estimate(status TEXT DEFAULT '''ROAD''', km TEXT DEFAULT '12.5', band TEXT DEFAULT '''B''',
                                 batches TEXT DEFAULT '''[{"batchNo":1},{"batchNo":2}]''::jsonb',
                                 fee TEXT DEFAULT '180000', version TEXT DEFAULT '1',
                                 policy TEXT DEFAULT 'md5(''freight-distance-policy:1'')::uuid',
                                 method TEXT DEFAULT 'BUDGET') RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint, '
        || 'planned_delivery_batches, cartons, volume_m3, weight_kg, whole_vehicles, computed_by, computed_at, method, '
        || 'origin_warehouse_id, delivery_province_code, route_kind, contingency_percent, status, not_priced_reason, '
        || 'estimated_cost, budget, batches, line_budgets, freight_policy_id, freight_policy_version, freight_status, '
        || 'freight_km, freight_band_code, freight_batches, freight_fee) VALUES (gen_random_uuid(), %L, 1, '
        || '''ON_DEMAND'', %L, 2, 20, 1.2, 130, %s, (SELECT id FROM identity.app_user LIMIT 1), NOW(), %L, %s, '
        || '''79'', %s, %s, %s, NULL, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)',
        md5('qa:qfs:quote')::uuid, repeat('b', 64),
        CASE WHEN method = 'BUDGET' THEN 'NULL' ELSE '''[]''::jsonb' END, method,
        CASE WHEN method = 'BUDGET' THEN quote_literal(md5('demo:wh:HCM')) || '::uuid' ELSE 'NULL' END,
        CASE WHEN method = 'BUDGET' THEN '''INTRA_PROVINCE''' ELSE 'NULL' END,
        CASE WHEN method = 'BUDGET' THEN '10' ELSE 'NULL' END,
        CASE WHEN method = 'BUDGET' THEN '''PRICED''' ELSE 'NULL' END,
        CASE WHEN method = 'BUDGET' THEN '1000000' ELSE 'NULL' END,
        CASE WHEN method = 'BUDGET' THEN '1100000' ELSE 'NULL' END,
        CASE WHEN method = 'BUDGET' THEN '''[]''::jsonb' ELSE 'NULL' END,
        CASE WHEN method = 'BUDGET' THEN '''[]''::jsonb' ELSE 'NULL' END,
        coalesce(policy, 'NULL'), coalesce(version, 'NULL'), coalesce(status, 'NULL'), coalesce(km, 'NULL'),
        coalesce(band, 'NULL'), coalesce(batches, 'NULL'), coalesce(fee, 'NULL'))
$$;

\echo '--- the version priced under'
SELECT pg_temp.expect_ok('P1 a road-priced row under version 1', pg_temp.estimate());
SELECT pg_temp.expect_fail_by('P2 version 2 named with version 1''s id', 'fk_quote_shipping_estimate_freight_policy',
    pg_temp.estimate(version => '2'));
SELECT pg_temp.expect_fail_by('P3 a status without the policy', 'ck_quote_shipping_estimate_freight_shape',
    pg_temp.estimate(policy => NULL, version => NULL));
SELECT pg_temp.expect_fail_by('P4 a VEHICLES row priced by distance', 'ck_quote_shipping_estimate_freight_shape',
    pg_temp.estimate(method => 'VEHICLES'));
SELECT pg_temp.expect_ok('P5 a budget row from before the policy: no freight at all',
    pg_temp.estimate(policy => NULL, version => NULL, status => NULL, km => NULL, band => NULL, batches => NULL,
                     fee => NULL));

\echo '--- priced or not'
SELECT pg_temp.expect_fail_by('S1 a status not in the list', 'ck_quote_shipping_estimate_freight_status',
    pg_temp.estimate(status => '''GUESSED''', km => NULL, band => NULL, batches => NULL, fee => NULL));
SELECT pg_temp.expect_ok('S2 a band chosen by hand: no km',
    pg_temp.estimate(status => '''BAND_BY_HAND''', km => NULL));
SELECT pg_temp.expect_fail_by('S3 a band chosen by hand with a km', 'ck_quote_shipping_estimate_freight_priced',
    pg_temp.estimate(status => '''BAND_BY_HAND'''));
SELECT pg_temp.expect_fail_by('S4 ROAD without a km', 'ck_quote_shipping_estimate_freight_priced',
    pg_temp.estimate(km => NULL));
SELECT pg_temp.expect_fail_by('S5 ROAD without a fee', 'ck_quote_shipping_estimate_freight_priced',
    pg_temp.estimate(fee => NULL));
SELECT pg_temp.expect_fail_by('S6 ROAD without its batches', 'ck_quote_shipping_estimate_freight_priced',
    pg_temp.estimate(batches => NULL));
SELECT pg_temp.expect_ok('S7 no distance and no band: the reason, nothing priced',
    pg_temp.estimate(status => '''NO_DESTINATION''', km => NULL, band => NULL, batches => NULL, fee => NULL));
SELECT pg_temp.expect_fail_by('S8 not priced with a fee', 'ck_quote_shipping_estimate_freight_priced',
    pg_temp.estimate(status => '''UNAVAILABLE''', km => NULL, band => NULL, batches => NULL));

\echo '--- the figures'
SELECT pg_temp.expect_fail_by('G1 a negative km', 'ck_quote_shipping_estimate_freight_figures',
    pg_temp.estimate(km => '-1'));
SELECT pg_temp.expect_fail_by('G2 a fee of part of a dong', 'ck_quote_shipping_estimate_freight_figures',
    pg_temp.estimate(fee => '180000.5'));
SELECT pg_temp.expect_fail_by('G3 a band code in lower case', 'ck_quote_shipping_estimate_freight_figures',
    pg_temp.estimate(band => '''b'''));
SELECT pg_temp.expect_fail_by('G4 one batch priced of two planned', 'ck_quote_shipping_estimate_freight_figures',
    pg_temp.estimate(batches => '''[{"batchNo":1}]''::jsonb'));

ROLLBACK;
