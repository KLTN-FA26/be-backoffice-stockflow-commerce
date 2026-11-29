-- =============================================================================
-- Adversarial checks of the Sales shipping estimate of a quote (V20270131000410; HOP-DONG-API-2 SE): an on-demand
-- estimate always holds its vehicles; the even-batch vehicles only with several planned batches; the kind, the planned
-- batches and the figures are what the service writes; the table is append-only, and an estimate belongs to a real
-- quote and a real user. Each rule is attacked by the statement that breaks only it (expect_fail_by names the rule).
-- Needs the demo seed's WF-02 quote. Rolled back at the end.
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

-- One row of the table with every column given, so each attack changes exactly one thing.
CREATE FUNCTION pg_temp.estimate(kind TEXT, batches INTEGER, whole TEXT, per_batch TEXT,
                                 cartons INTEGER DEFAULT 10, volume NUMERIC DEFAULT 1.5, weight NUMERIC DEFAULT 50,
                                 quote UUID DEFAULT md5('demo:wf02:quote')::uuid,
                                 computed_by UUID DEFAULT md5('demo:user:editor')::uuid,
                                 id UUID DEFAULT gen_random_uuid()) RETURNS TEXT LANGUAGE sql AS $$
    SELECT format('INSERT INTO ordering.quote_shipping_estimate (id, quote_id, revision, kind, lines_fingerprint, '
        || 'planned_delivery_batches, cartons, volume_m3, weight_kg, missing, whole_vehicles, per_batch_vehicles, '
        || 'computed_by, computed_at) VALUES (%L, %L, 1, %L, repeat(''a'', 64), %s, %s, %s, %s, ''[]'', %s, %s, %L, '
        || 'NOW())', id, quote, kind, batches, cartons, volume, weight,
        coalesce(quote_literal(whole) || '::jsonb', 'NULL'), coalesce(quote_literal(per_batch) || '::jsonb', 'NULL'),
        computed_by)
$$;

SELECT pg_temp.expect_true('F0 the demo seed has the WF-02 quote and the editor to compute with',
    EXISTS (SELECT 1 FROM ordering.quote WHERE id = md5('demo:wf02:quote')::uuid)
    AND EXISTS (SELECT 1 FROM identity.app_user WHERE id = md5('demo:user:editor')::uuid));

\echo '--- what an estimate holds (ck_quote_shipping_estimate_*)'
SELECT pg_temp.expect_ok('Q1 an on-demand estimate with its vehicles, the even batch''s too',
    pg_temp.estimate('ON_DEMAND', 2, '[]', '{"totals": {}, "options": []}', id => md5('qa99se:od')::uuid));
SELECT pg_temp.expect_ok('Q2 a sent snapshot without vehicles (Sales never asked)',
    pg_temp.estimate('SENT', 1, NULL, NULL, id => md5('qa99se:sent')::uuid));
SELECT pg_temp.expect_fail_by('Q3 an on-demand estimate without vehicles', 'ck_quote_shipping_estimate_on_demand',
    pg_temp.estimate('ON_DEMAND', 1, NULL, NULL));
SELECT pg_temp.expect_fail_by('Q4 even-batch vehicles of a single planned batch',
    'ck_quote_shipping_estimate_per_batch', pg_temp.estimate('SENT', 1, '[]', '{"options": []}'));
SELECT pg_temp.expect_fail_by('Q5 a kind the service does not write', 'ck_quote_shipping_estimate_kind',
    pg_temp.estimate('DRAFT', 1, '[]', NULL));
SELECT pg_temp.expect_fail_by('Q6 no planned batch', 'ck_quote_shipping_estimate_batches',
    pg_temp.estimate('SENT', 0, NULL, NULL));
SELECT pg_temp.expect_fail_by('Q7 more planned batches than a contract holds', 'ck_quote_shipping_estimate_batches',
    pg_temp.estimate('SENT', 21, NULL, NULL));
SELECT pg_temp.expect_fail_by('Q8 negative cartons', 'ck_quote_shipping_estimate_cartons',
    pg_temp.estimate('SENT', 1, NULL, NULL, cartons => -1));
SELECT pg_temp.expect_fail_by('Q9 a negative volume', 'ck_quote_shipping_estimate_volume',
    pg_temp.estimate('SENT', 1, NULL, NULL, volume => -0.001));
SELECT pg_temp.expect_fail_by('Q10 a negative weight', 'ck_quote_shipping_estimate_weight',
    pg_temp.estimate('SENT', 1, NULL, NULL, weight => -0.1));
SELECT pg_temp.expect_fail_by('Q11 a quote that does not exist', 'fk_quote_shipping_estimate_quote',
    pg_temp.estimate('SENT', 1, NULL, NULL, quote => gen_random_uuid()));
SELECT pg_temp.expect_fail_by('Q12 a user that does not exist', 'fk_quote_shipping_estimate_computed_by',
    pg_temp.estimate('SENT', 1, NULL, NULL, computed_by => gen_random_uuid()));

\echo '--- an estimate is a record of what was reckoned (tg_quote_shipping_estimate_append_only)'
SELECT pg_temp.expect_fail_by('Q13 an estimate changed afterwards', 'append-only', $q$
    UPDATE ordering.quote_shipping_estimate SET cartons = 11 WHERE id = md5('qa99se:sent')::uuid $q$);
SELECT pg_temp.expect_fail_by('Q14 an estimate deleted while its quote stands', 'rows leave only with their parent', $q$
    DELETE FROM ordering.quote_shipping_estimate WHERE id = md5('qa99se:od')::uuid $q$);
SELECT pg_temp.expect_true('Q15 both rows are still there', (SELECT count(*) FROM ordering.quote_shipping_estimate
    WHERE id IN (md5('qa99se:od')::uuid, md5('qa99se:sent')::uuid)) = 2);

ROLLBACK;
