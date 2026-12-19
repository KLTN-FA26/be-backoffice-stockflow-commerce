-- =============================================================================
-- Checks of V20270421002100__ordering_drop_cost_requests: the per-SKU cost requests are gone - their tables, their
-- functions, their permission and every grant of it - and what they shared stays (the SKU match trigger function of
-- the cost sheets, the policy's costing hours). Rolled back.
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

SELECT pg_temp.expect_true('CR1 the cost request tables are dropped',
    to_regclass('ordering.cost_request') IS NULL AND to_regclass('ordering.cost_request_source') IS NULL);
SELECT pg_temp.expect_true('CR2 their functions are dropped',
    NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname = 'ordering'
                   AND p.proname IN ('check_cost_request', 'check_cost_request_source_withdrawn_frozen',
                                     'is_carton_counts')));
SELECT pg_temp.expect_true('CR3 no SQL function of the schema names a cost request any more',
    NOT EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname IN ('ordering', 'payment', 'design', 'product', 'platform')
                   AND p.prosrc ~ 'cost_request(_source)?\M'));
SELECT pg_temp.expect_true('CR4 the shared SKU match function stays (the cost sheets'' trigger uses it)',
    EXISTS (SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
             WHERE n.nspname = 'ordering' AND p.proname = 'check_customer_sku_matches'));
SELECT pg_temp.expect_true('CR5 the permission sales-cost-requests and every grant of it are gone',
    NOT EXISTS (SELECT 1 FROM identity.permission WHERE resource = 'sales-cost-requests')
    AND NOT EXISTS (SELECT 1 FROM identity.permission WHERE code LIKE 'sales-cost-requests:%'));
SELECT pg_temp.expect_true('CR6 the policy keeps its costing hours (the pricing request''s costing step)',
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = 'ordering' AND table_name = 'pricing_policy'
               AND column_name = 'cost_request_due_hours'));

ROLLBACK;
