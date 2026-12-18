-- =============================================================================
-- Adversarial checks: P7b - the contract's shortfall terms (V20270401000300; kltn-docs 14 BR-28, BR-50; GT-19, GT-27).
-- shortfall_choice_days (1-30) and failed_delivery_fee_clause are written together, on a DRAFT only, never removed;
-- the contracts SENT or further at the migration keep none (before the rule), the drafts got the standard ones.
-- Needs the demo seed. Rolled back at the end.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_fail(label TEXT, stmt TEXT) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    BEGIN
        EXECUTE stmt;
        SET CONSTRAINTS ALL IMMEDIATE;
        SET CONSTRAINTS ALL DEFERRED;
    EXCEPTION WHEN OTHERS THEN
        RAISE NOTICE 'ok    %  [%]', label, left(SQLERRM, 110);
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

-- 1. The migration: a contract out for signing or signed is of before the rule; a draft has the standard terms. A
--    contract drawn up since (the demo's order from a pricing request, V20270421009000) was sent with them.
SELECT pg_temp.expect_true('SR1 no contract sent or further carries the shortfall terms it was not signed with',
    NOT EXISTS (SELECT 1 FROM ordering.sales_contract c
                  JOIN ordering.customer_order o ON o.id = c.order_id
                 WHERE c.status <> 'DRAFT' AND c.shortfall_choice_days IS NOT NULL
                   AND o.pricing_request_id IS NULL));
SELECT pg_temp.expect_true('SR2 the demo has a draft and a signed contract',
    EXISTS (SELECT 1 FROM ordering.sales_contract WHERE status = 'DRAFT')
    AND EXISTS (SELECT 1 FROM ordering.sales_contract WHERE status = 'SIGNED'));
SELECT pg_temp.expect_true('SR3 every draft carries 7 days and the fee clause',
    NOT EXISTS (SELECT 1 FROM ordering.sales_contract WHERE status = 'DRAFT'
                   AND (shortfall_choice_days IS DISTINCT FROM 7 OR failed_delivery_fee_clause IS NOT TRUE)));

CREATE TEMP TABLE fx AS
SELECT (SELECT id FROM ordering.sales_contract WHERE status = 'DRAFT' ORDER BY id LIMIT 1) AS draft_id,
       (SELECT id FROM ordering.sales_contract WHERE status = 'SIGNED' ORDER BY id LIMIT 1) AS signed_id;

-- 2. The CHECKs.
SELECT pg_temp.expect_fail('SR4 days to choose are 1 to 30 (0)',
    format($$UPDATE ordering.sales_contract SET shortfall_choice_days = 0 WHERE id = %L$$, (SELECT draft_id FROM fx)));
SELECT pg_temp.expect_fail('SR5 days to choose are 1 to 30 (31)',
    format($$UPDATE ordering.sales_contract SET shortfall_choice_days = 31 WHERE id = %L$$, (SELECT draft_id FROM fx)));
SELECT pg_temp.expect_fail('SR6 the two terms go together',
    format($$UPDATE ordering.sales_contract SET failed_delivery_fee_clause = NULL WHERE id = %L$$,
           (SELECT draft_id FROM fx)));

-- 3. Sales type them on a draft.
SELECT pg_temp.expect_ok('SR7 a draft takes other days and the fee clause taken out',
    format($$UPDATE ordering.sales_contract SET shortfall_choice_days = 14, failed_delivery_fee_clause = FALSE
              WHERE id = %L$$, (SELECT draft_id FROM fx)));
SELECT pg_temp.expect_fail('SR8 a draft''s terms are never removed (GT-27 is the contracts of before)',
    format($$UPDATE ordering.sales_contract SET shortfall_choice_days = NULL, failed_delivery_fee_clause = NULL
              WHERE id = %L$$, (SELECT draft_id FROM fx)));

-- 4. Once sent, they are what the customer signs.
SELECT pg_temp.expect_fail('SR9 a signed contract is not given the shortfall terms afterwards',
    format($$UPDATE ordering.sales_contract SET shortfall_choice_days = 7, failed_delivery_fee_clause = TRUE
              WHERE id = %L$$, (SELECT signed_id FROM fx)));
SELECT pg_temp.expect_ok('SR10 a signed contract''s unchanged terms pass a write of its other columns',
    format($$UPDATE ordering.sales_contract SET shortfall_choice_days = shortfall_choice_days WHERE id = %L$$,
           (SELECT signed_id FROM fx)));

-- 5. The threshold is the quantity tolerance, documented as such.
SELECT pg_temp.expect_true('SR11 quantity_tolerance_percent says it is the small-shortfall threshold',
    col_description('ordering.sales_contract'::regclass,
                    (SELECT attnum FROM pg_attribute WHERE attrelid = 'ordering.sales_contract'::regclass
                        AND attname = 'quantity_tolerance_percent')) LIKE '%small-shortfall threshold%');

ROLLBACK;
