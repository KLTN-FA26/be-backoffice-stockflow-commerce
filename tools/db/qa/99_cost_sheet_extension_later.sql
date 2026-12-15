-- =============================================================================
-- Adversarial checks: an extension never shortens a cost sheet (quote rework 2026-12-15, ADR-0021; KE-HOACH 3.2c T1b;
-- SOAT-CODE-5 F1; V20270420001900__ordering_cost_sheet_extension_later):
--   - an EXTENDED sheet ending the day its source ends, or earlier, is refused (tg_sku_cost_sheet_extension_later);
--   - one ending later is accepted; a typed sheet ending earlier than the one it replaces is not this rule's business.
-- Uses the demo SKU LY-GIAY-DEMO-12OZ-DO, whose demo sheet is taken away first. Rolled back.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;

CREATE FUNCTION pg_temp.expect_fail(label TEXT, rule TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    refused_by TEXT;
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        GET STACKED DIAGNOSTICS refused_by = CONSTRAINT_NAME;
        IF position(rule IN SQLERRM) = 0 AND refused_by IS DISTINCT FROM rule THEN
            RAISE EXCEPTION 'FAIL  %: refused, but not by %: % [%]', label, rule, SQLERRM, refused_by;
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
SELECT (SELECT id FROM identity.app_user ORDER BY username = 'demo.ketoan' DESC, id LIMIT 1) AS user_id,
       (now() AT TIME ZONE 'Asia/Ho_Chi_Minh')::date AS today;

DELETE FROM ordering.sku_cost_sheet WHERE id = md5('cost-sheet:LY-GIAY-DEMO-12OZ-DO')::uuid;

-- A sheet of DO named `sheet_id`, of `origin` from `source` (null: none), from `valid_from` to `valid_until`, entered
-- now, breaks 1 @ 1000 and 10 @ 900; `replaces` (null: none) superseded by it in the same statement.
CREATE FUNCTION pg_temp.sheet(sheet_id TEXT, origin TEXT, source TEXT, valid_from DATE, valid_until DATE,
                              replaces TEXT DEFAULT NULL) RETURNS TEXT LANGUAGE sql AS $$
    SELECT CASE WHEN replaces IS NULL THEN '' ELSE format($f$
        UPDATE ordering.sku_cost_sheet SET status = 'SUPERSEDED', superseded_at = NOW(),
               superseded_by_id = md5(%L)::uuid WHERE id = md5(%L)::uuid; $f$, sheet_id, replaces) END
        || format($f$
        INSERT INTO ordering.sku_cost_sheet (id, customer_sku_id, sku, customer_id, status, valid_from, valid_until,
                                            origin, source_sheet_id, entered_by, entered_at)
        SELECT md5(%L)::uuid, s.id, s.sku, s.customer_id, 'ACTIVE', %L, %L, %L, %s, (SELECT user_id FROM qa_ref), NOW()
          FROM product.customer_skus s WHERE s.sku = 'LY-GIAY-DEMO-12OZ-DO';
        INSERT INTO ordering.sku_cost_break (cost_sheet_id, min_cartons, unit_cost)
        VALUES (md5(%L)::uuid, 1, 1000), (md5(%L)::uuid, 10, 900) $f$,
        sheet_id, valid_from, valid_until, origin,
        CASE WHEN source IS NULL THEN 'NULL' ELSE format('md5(%L)::uuid', source) END, sheet_id, sheet_id)
$$;

SELECT pg_temp.expect_true('E0 a user and DO exist, DO has no sheet in force',
    (SELECT user_id IS NOT NULL FROM qa_ref)
    AND EXISTS (SELECT 1 FROM product.customer_skus WHERE sku = 'LY-GIAY-DEMO-12OZ-DO')
    AND NOT EXISTS (SELECT 1 FROM ordering.sku_cost_sheet WHERE sku = 'LY-GIAY-DEMO-12OZ-DO' AND status = 'ACTIVE'));
SELECT pg_temp.expect_ok('E1 DO''s typed sheet runs 60 days',
    pg_temp.sheet('qa-ext:a1', 'ENTERED', NULL, today, today + 60)) FROM qa_ref;
SELECT pg_temp.expect_fail('E2 an extension ending the day its source ends', 'tg_sku_cost_sheet_extension_later',
    pg_temp.sheet('qa-ext:same', 'EXTENDED', 'qa-ext:a1', today, today + 60, 'qa-ext:a1')) FROM qa_ref;
SELECT pg_temp.expect_fail('E3 an extension cutting 30 days off its source', 'tg_sku_cost_sheet_extension_later',
    pg_temp.sheet('qa-ext:short', 'EXTENDED', 'qa-ext:a1', today, today + 30, 'qa-ext:a1')) FROM qa_ref;
SELECT pg_temp.expect_ok('E4 an extension a day longer than its source',
    pg_temp.sheet('qa-ext:a2', 'EXTENDED', 'qa-ext:a1', today, today + 61, 'qa-ext:a1')) FROM qa_ref;
SELECT pg_temp.expect_ok('E5 a typed sheet may end before the one it replaces (a new cost, not an extension)',
    pg_temp.sheet('qa-ext:a3', 'ENTERED', NULL, today, today + 10, 'qa-ext:a2')) FROM qa_ref;
SELECT pg_temp.expect_true('E6 DO''s sheet in force is the last typed one',
    (SELECT id = md5('qa-ext:a3')::uuid FROM ordering.sku_cost_sheet
      WHERE sku = 'LY-GIAY-DEMO-12OZ-DO' AND status = 'ACTIVE'));

ROLLBACK;
