-- =============================================================================
-- Checks of the SKU-level cost sheets of before, closed by the quote rework of 18/12 (ADR-0022, D4;
-- V20270421002000 step 1 and 2):
--   - no sheet is in force without naming its pricing request (ck_sku_cost_sheet_in_force_of_request): the demo's
--     SKU-level sheets still in force were CLOSED, all are kept (the bands on sent quotes point at them);
--   - a SKU-level sheet is neither inserted in force nor brought back into force;
--   - no draft quote is left that names no pricing request (cancelled by the migration, with its reason).
-- Needs the demo seed. Rolled back.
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
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today,
       (SELECT id FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO') AS do_id;

SELECT pg_temp.expect_true('L0 a user and the demo SKU DO exist',
    (SELECT user_id IS NOT NULL AND do_id IS NOT NULL FROM qa_ref));
SELECT pg_temp.expect_true('L1 no sheet is in force without its pricing request',
    NOT EXISTS (SELECT 1 FROM ordering.sku_cost_sheet WHERE status = 'ACTIVE' AND pricing_request_id IS NULL));
SELECT pg_temp.expect_true('L2 the demo''s SKU-level sheets are kept, none in force (CLOSED, or SUPERSEDED before)',
    EXISTS (SELECT 1 FROM ordering.sku_cost_sheet WHERE id = md5('cost-sheet:LY-GIAY-DEMO-12OZ-DO')::uuid)
    AND NOT EXISTS (SELECT 1 FROM ordering.sku_cost_sheet s JOIN product.customer_skus c ON c.sku = s.sku
                     WHERE s.id = md5('cost-sheet:' || c.sku)::uuid AND s.status = 'ACTIVE'));
SELECT pg_temp.expect_fail_by('L3 a SKU-level sheet typed in force', 'ck_sku_cost_sheet_in_force_of_request', $q$
    INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                        origin, entered_by, entered_at)
    SELECT md5('qa-csl:typed')::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', r.today, r.today + 30, 'ENTERED',
           r.user_id, NOW()
      FROM product.customer_skus s, qa_ref r WHERE s.id = r.do_id;
    INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
    VALUES (md5('qa-csl:typed')::uuid, 1, 1000) $q$);
SELECT pg_temp.expect_fail_by('L4 a closed SKU-level sheet brought back into force',
    'ck_sku_cost_sheet_in_force_of_request', $q$
    UPDATE ordering.sku_cost_sheet SET status = 'ACTIVE'
     WHERE id = (SELECT id FROM ordering.sku_cost_sheet WHERE status = 'CLOSED' AND pricing_request_id IS NULL
                  ORDER BY id LIMIT 1) $q$);
SELECT pg_temp.expect_true('L5 no draft names no pricing request: the migration cancelled them',
    NOT EXISTS (SELECT 1 FROM ordering.quote WHERE status = 'DRAFT' AND pricing_request_id IS NULL
                                               AND sent_at IS NULL));

ROLLBACK;
\echo 'PASS 99_cost_sheet_closed_legacy'
