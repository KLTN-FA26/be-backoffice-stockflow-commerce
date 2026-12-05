-- =============================================================================
-- Adversarial checks of the vehicle budget's removal (V20270323000100 and V20270323000200, owner decision 2026-12-05):
--   - a quote's estimate is now a DISTANCE row: its route and lines, a fee status said when asked on demand, and none of the vehicle
--     budget's columns (route kind, contingency, status, reason, cost, budget, batches) - ck_quote_shipping_estimate_budget_shape;
--   - a SENT DISTANCE row, and only a SENT one, carries the fee and the surcharges sent (ck_..._sent_fee); an ON_DEMAND
--     DISTANCE row needs no vehicles (ck_..._on_demand); it prices by distance (ck_..._freight_shape); append-only;
--   - a BUDGET row written before is still a valid row (history);
--   - the quote line's budget per carton, the contingency tables and the freight P&L permission are gone.
-- Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule; CHECKs are tested in the
-- order of their names, so each attack keeps every rule named before it whole). Needs the demo seed's WF-02 customer,
-- the HCM warehouse, a user and policy version 1. Rolled back at the end.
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
VALUES (md5('qa:dvb:quote')::uuid, 'QT-QA-DVB', gen_random_uuid(), 'c0000000-0000-4000-8000-000000000001', 'DRAFT',
        NOW() + INTERVAL '7 days');

-- A DISTANCE estimate row of 2 planned batches, priced by road; each argument is SQL text (NULL for none), so every
-- attack changes exactly one thing.
CREATE FUNCTION pg_temp.estimate(kind TEXT DEFAULT 'ON_DEMAND', method TEXT DEFAULT 'DISTANCE',
                                 origin TEXT DEFAULT 'md5(''demo:wh:HCM'')::uuid',
                                 route TEXT DEFAULT NULL, contingency TEXT DEFAULT NULL, status TEXT DEFAULT NULL,
                                 reason TEXT DEFAULT NULL, cost TEXT DEFAULT NULL, budget TEXT DEFAULT NULL,
                                 batches TEXT DEFAULT NULL, lines TEXT DEFAULT '''[]''::jsonb',
                                 fee TEXT DEFAULT NULL, surcharges TEXT DEFAULT NULL,
                                 freight TEXT DEFAULT '''ROAD''', vehicles TEXT DEFAULT NULL,
                                 id TEXT DEFAULT 'gen_random_uuid()') RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint, '
        || 'planned_delivery_batches, cartons, volume_m3, weight_kg, whole_vehicles, computed_by, computed_at, method, '
        || 'origin_warehouse_id, delivery_province_code, route_kind, contingency_percent, status, not_priced_reason, '
        || 'estimated_cost, budget, batches, line_budgets, shipping_fee, surcharges, freight_policy_id, '
        || 'freight_policy_version, freight_status, freight_km, freight_band_code, freight_batches, freight_fee, '
        || 'freight_origin_key) VALUES (%s, %L, 1, %L, %L, 2, 20, 1.2, 130, %s, (SELECT id FROM identity.app_user '
        || 'LIMIT 1), NOW(), %L, %s, ''79'', %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)',
        id, md5('qa:dvb:quote')::uuid, kind, repeat('d', 64), coalesce(vehicles, 'NULL'), method,
        coalesce(origin, 'NULL'), coalesce(route, 'NULL'), coalesce(contingency, 'NULL'), coalesce(status, 'NULL'),
        coalesce(reason, 'NULL'), coalesce(cost, 'NULL'), coalesce(budget, 'NULL'), coalesce(batches, 'NULL'),
        coalesce(lines, 'NULL'), coalesce(fee, 'NULL'), coalesce(surcharges, 'NULL'),
        CASE WHEN freight IS NULL THEN 'NULL' ELSE 'md5(''freight-distance-policy:1'')::uuid' END,
        CASE WHEN freight IS NULL THEN 'NULL' ELSE '1' END, coalesce(freight, 'NULL'),
        CASE WHEN freight = '''ROAD''' THEN '12.5' ELSE 'NULL' END,
        CASE WHEN freight = '''ROAD''' THEN '''B''' ELSE 'NULL' END,
        CASE WHEN freight = '''ROAD''' THEN '''[{"batchNo":1},{"batchNo":2}]''::jsonb' ELSE 'NULL' END,
        CASE WHEN freight = '''ROAD''' THEN '180000' ELSE 'NULL' END,
        CASE WHEN freight = '''ROAD''' THEN '''10.753000,106.729000''' ELSE 'NULL' END)
$$;

\echo '--- the estimate a quote is sent with: method DISTANCE (ck_quote_shipping_estimate_budget_shape)'
SELECT pg_temp.expect_ok('D1 an on-demand estimate priced by road',
    pg_temp.estimate(id => quote_literal(md5('qa:dvb:row')) || '::uuid'));
SELECT pg_temp.expect_ok('D2 an on-demand estimate not priced (no destination point)',
    pg_temp.estimate(freight => '''NO_DESTINATION'''));
SELECT pg_temp.expect_ok('D3 a sent estimate with the fee and the surcharges sent',
    pg_temp.estimate(kind => 'SENT', fee => '180000', surcharges => '''[]''::jsonb'));
SELECT pg_temp.expect_fail_by('D4 a route kind', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(route => '''INTRA_PROVINCE'''));
SELECT pg_temp.expect_fail_by('D5 a contingency', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(contingency => '10'));
SELECT pg_temp.expect_fail_by('D6 a vehicle budget status', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(status => '''NOT_PRICED''', reason => '''TIMED_OUT'''));
SELECT pg_temp.expect_fail_by('D7 a cost and a budget', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(cost => '1000000', budget => '1100000'));
SELECT pg_temp.expect_fail_by('D8 vehicles per batch', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(batches => '''[]''::jsonb'));
SELECT pg_temp.expect_fail_by('D9 no origin warehouse', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(origin => NULL));
SELECT pg_temp.expect_fail_by('D10 no lines', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(lines => NULL));
SELECT pg_temp.expect_fail_by('D11 lines that are not an array', 'ck_quote_shipping_estimate_budget_shape',
    pg_temp.estimate(lines => '''{}''::jsonb'));
SELECT pg_temp.expect_fail_by('D12 an on-demand estimate saying nothing of the fee by distance',
    'ck_quote_shipping_estimate_budget_shape', pg_temp.estimate(freight => NULL));
-- V20270323000200: the SENT copy of a vehicle budget estimate made before the fee by distance says nothing of it either.
SELECT pg_temp.expect_ok('D13 a sent copy of an estimate from before the fee by distance',
    pg_temp.estimate(kind => 'SENT', fee => '180000', surcharges => '''[]''::jsonb', freight => NULL));

\echo '--- only a sent row carries the fee sent (ck_quote_shipping_estimate_sent_fee)'
SELECT pg_temp.expect_fail_by('E1 a sent estimate without the fee', 'ck_quote_shipping_estimate_sent_fee',
    pg_temp.estimate(kind => 'SENT'));
SELECT pg_temp.expect_fail_by('E2 an on-demand estimate with a fee', 'ck_quote_shipping_estimate_sent_fee',
    pg_temp.estimate(fee => '180000', surcharges => '''[]''::jsonb'));
SELECT pg_temp.expect_fail_by('E3 a fee without the surcharges', 'ck_quote_shipping_estimate_sent_fee',
    pg_temp.estimate(kind => 'SENT', fee => '180000'));

\echo '--- the rows before stay valid, and the table stays append-only'
SELECT pg_temp.expect_ok('H1 a vehicle budget row as written before 2026-12-05',
    pg_temp.estimate(method => 'BUDGET', route => '''INTRA_PROVINCE''', contingency => '10',
                     status => '''PRICED''', cost => '1000000', budget => '1100000', batches => '''[]''::jsonb'));
SELECT pg_temp.expect_ok('H2 a vehicle estimate row of role screens wave 2',
    pg_temp.estimate(method => 'VEHICLES', origin => NULL, lines => NULL, freight => NULL,
                     vehicles => '''[]''::jsonb'));
SELECT pg_temp.expect_fail_by('H3 an estimate rewritten', 'append-only', $q$
    UPDATE ordering.quote_shipping_estimate SET cartons = 21 WHERE id = md5('qa:dvb:row')::uuid $q$);
SELECT pg_temp.expect_fail_by('H4 an estimate deleted', 'append-only', $q$
    DELETE FROM ordering.quote_shipping_estimate WHERE id = md5('qa:dvb:row')::uuid $q$);

\echo '--- what went with the vehicle budget'
SELECT pg_temp.expect_true('G1 the quote line has no budget per carton', NOT EXISTS (
    SELECT 1 FROM information_schema.columns WHERE table_schema = 'ordering' AND table_name = 'quote_line'
       AND column_name = 'freight_budget_per_carton'));
SELECT pg_temp.expect_true('G2 no contingency table and no change log of it', NOT EXISTS (
    SELECT 1 FROM information_schema.tables WHERE table_schema = 'ordering'
       AND table_name IN ('freight_budget_setting', 'freight_budget_setting_change')));
SELECT pg_temp.expect_true('G3 no freight P&L permission, so no role holds it', NOT EXISTS (
    SELECT 1 FROM identity.permission WHERE resource = 'reporting-freight-pnl'));
SELECT pg_temp.expect_true('G4 the freight settings permission stays (the distance policy is under it)',
    (SELECT count(*) FROM identity.permission WHERE resource = 'sales-freight-budget-settings') = 2);

ROLLBACK;
