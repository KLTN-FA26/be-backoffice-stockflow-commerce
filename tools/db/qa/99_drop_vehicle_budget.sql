-- =============================================================================
-- Adversarial checks of the vehicle budget's removal (V20270323000100 and V20270323000200, owner decision 2026-12-05):
--   - the quote's estimate rows these checks attacked went with ordering.quote_shipping_estimate (V20270421006010,
--     owner decision 18/12/2026: no shipping fee, the unit price carries freight);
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
