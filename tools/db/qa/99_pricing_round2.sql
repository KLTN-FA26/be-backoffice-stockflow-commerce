-- =============================================================================
-- Adversarial checks of pricing round 2 (V20270306000100; audit 2026-12-03 items 5 and 9):
--   - a budget estimate with an unmeasured line is INCOMPLETE: admitted as a status, never priced;
--   - freight_origin_key: `none` or `lat,lng` at 6 decimals, only on a row that says something of the freight, and a
--     ROAD row never says there was no origin;
-- Needs the demo seed's WF-02 customer, the HCM warehouse, a user and policy version 1. Rolled back at the end.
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
VALUES (md5('qa:pr2:quote')::uuid, 'QT-QA-PR2', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days');

-- A budget estimate row of 2 planned batches with the freight columns given (SQL text, NULL for none).
CREATE FUNCTION pg_temp.estimate(status TEXT DEFAULT '''ROAD''', km TEXT DEFAULT '12.5', band TEXT DEFAULT '''B''',
                                 batches TEXT DEFAULT '''[{"batchNo":1},{"batchNo":2}]''::jsonb',
                                 fee TEXT DEFAULT '180000', version TEXT DEFAULT '1',
                                 policy TEXT DEFAULT 'md5(''freight-distance-policy:1'')::uuid',
                                 method TEXT DEFAULT 'BUDGET', origin TEXT DEFAULT NULL) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint, '
        || 'planned_delivery_batches, cartons, volume_m3, weight_kg, whole_vehicles, computed_by, computed_at, method, '
        || 'origin_warehouse_id, delivery_province_code, route_kind, contingency_percent, status, not_priced_reason, '
        || 'estimated_cost, budget, batches, line_budgets, freight_policy_id, freight_policy_version, freight_status, '
        || 'freight_km, freight_band_code, freight_batches, freight_fee, freight_origin_key) VALUES (gen_random_uuid(), %L, 1, '
        || '''ON_DEMAND'', %L, 2, 20, 1.2, 130, %s, (SELECT id FROM identity.app_user LIMIT 1), NOW(), %L, %s, '
        || '''79'', %s, %s, %s, NULL, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)',
        md5('qa:pr2:quote')::uuid, repeat('c', 64),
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
        coalesce(band, 'NULL'), coalesce(batches, 'NULL'), coalesce(fee, 'NULL'), coalesce(origin, 'NULL'))
$$;

\echo '--- item 5: INCOMPLETE'
SELECT pg_temp.expect_ok('I1 an unmeasured line: INCOMPLETE, nothing priced',
    pg_temp.estimate(status => '''INCOMPLETE''', km => NULL, band => NULL, batches => NULL, fee => NULL));
SELECT pg_temp.expect_fail_by('I2 INCOMPLETE with a fee', 'ck_quote_shipping_estimate_freight_priced',
    pg_temp.estimate(status => '''INCOMPLETE''', km => NULL));

\echo '--- item 9: the origin an estimate was asked from'
SELECT pg_temp.expect_ok('O1 a road-priced row from an origin', pg_temp.estimate(origin => '''10.753000,106.729000'''));
SELECT pg_temp.expect_ok('O2 not priced, no origin then',
    pg_temp.estimate(status => '''NO_ORIGIN''', km => NULL, band => NULL, batches => NULL, fee => NULL,
                     origin => '''none'''));
SELECT pg_temp.expect_fail_by('O3 a ROAD row that says there was no origin',
    'ck_quote_shipping_estimate_freight_road_origin', pg_temp.estimate(origin => '''none'''));
SELECT pg_temp.expect_fail_by('O4 an origin key of another shape', 'ck_quote_shipping_estimate_freight_origin',
    pg_temp.estimate(origin => '''10.75,106.72'''));
SELECT pg_temp.expect_fail_by('O5 an origin on a row that says nothing of the freight',
    'ck_quote_shipping_estimate_freight_origin',
    pg_temp.estimate(policy => NULL, version => NULL, status => NULL, km => NULL, band => NULL, batches => NULL,
                     fee => NULL, origin => '''none'''));

\echo '--- owner decision 2026-12-05: the freight P&L grant is gone again (V20270319000100)'
SELECT pg_temp.expect_true('P1 no reporting-freight-pnl permission, so no role holds it', NOT EXISTS (
    SELECT 1 FROM identity.permission WHERE resource = 'reporting-freight-pnl'));
SELECT pg_temp.expect_true('P2 Sales keep the freight settings'' READ (the distance policy is under it)', EXISTS (
    SELECT 1 FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id AND r.code = 'SALES_STAFF'
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = 'sales-freight-budget-settings:READ'));

ROLLBACK;
