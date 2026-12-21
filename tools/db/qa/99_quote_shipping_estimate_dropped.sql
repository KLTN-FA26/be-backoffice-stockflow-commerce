-- =============================================================================
-- The quote's shipping estimate is gone (V20270421006010, owner decision 18/12/2026: no shipping fee line, the unit
-- cost carries freight): no table, no trigger of it, and no function body naming it. Read only.
-- =============================================================================
\set ON_ERROR_STOP on
BEGIN;
CREATE FUNCTION pg_temp.expect_true(label TEXT, condition BOOLEAN) RETURNS void LANGUAGE plpgsql AS $$
BEGIN
    IF condition IS NOT TRUE THEN
        RAISE EXCEPTION 'FAIL  %', label;
    END IF;
    RAISE NOTICE 'ok    %', label;
END $$;

SELECT pg_temp.expect_true('Q1 no ordering.quote_shipping_estimate', to_regclass('ordering.quote_shipping_estimate') IS NULL);
SELECT pg_temp.expect_true('Q2 no trigger of it left', NOT EXISTS (
    SELECT 1 FROM pg_trigger WHERE tgname = 'tg_quote_shipping_estimate_append_only'));
SELECT pg_temp.expect_true('Q3 no function body names it', NOT EXISTS (
    SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
     WHERE n.nspname NOT IN ('pg_catalog', 'information_schema') AND p.prosrc LIKE '%quote_shipping_estimate%'));
SELECT pg_temp.expect_true('Q4 the quote itself stays', to_regclass('ordering.quote') IS NOT NULL);

ROLLBACK;
