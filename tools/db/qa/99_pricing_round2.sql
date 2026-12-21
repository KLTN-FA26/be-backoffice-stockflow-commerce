-- =============================================================================
-- Adversarial checks of pricing round 2 (V20270306000100; audit 2026-12-03 items 5 and 9). Items 5 and 9 were about the
-- quote's shipping estimate rows, dropped with ordering.quote_shipping_estimate by V20270421006010 (owner decision
-- 18/12/2026: no shipping fee, the unit price carries freight); what is left is the freight P&L grant's removal.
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
\echo '--- owner decision 2026-12-05: the freight P&L grant is gone again (V20270323000100)'
SELECT pg_temp.expect_true('P1 no reporting-freight-pnl permission, so no role holds it', NOT EXISTS (
    SELECT 1 FROM identity.permission WHERE resource = 'reporting-freight-pnl'));
SELECT pg_temp.expect_true('P2 Sales keep the freight settings'' READ (the distance policy is under it)', EXISTS (
    SELECT 1 FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id AND r.code = 'SALES_STAFF'
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = 'sales-freight-budget-settings:READ'));

ROLLBACK;
