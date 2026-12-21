-- =============================================================================
-- Adversarial checks of the pricing settings (pricing plan 2026-12-03 sections 1 and 3, Q6; migrations
-- ordering_price_approval_setting, ordering_plate_fee_default, identity_pricing_settings_permissions), and that they are
-- gone:
--   - the price-approval threshold went with B2.3 (a price is measured against its margin band, ADR-0021);
--   - the default plate fees, their log and sales-pricing-settings:* went with B2.5 (V20270420002110): a plate fee starts
--     from what the plates cost, kept on the plate set by the Production Coordinator; no role keeps a grant of it.
-- Rolled back at the end.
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

-- ---- the threshold (Q6) is gone (B2.3, V20270420001100) ------------------------------------------------------------

SELECT pg_temp.expect_true('T1 the price-approval threshold and its log are dropped',
    to_regclass('ordering.price_approval_setting') IS NULL
    AND to_regclass('ordering.price_approval_setting_change') IS NULL);

-- ---- the default plate fees are gone (B2.5, V20270420002110) -------------------------------------------------------

SELECT pg_temp.expect_true('F1 the default plate fees and their log are dropped',
    to_regclass('ordering.plate_fee_default') IS NULL
    AND to_regclass('ordering.plate_fee_default_change') IS NULL);

-- ---- and their permission ------------------------------------------------------------------------------------------

SELECT pg_temp.expect_true('G1 no permission of sales-pricing-settings is left',
    NOT EXISTS (SELECT 1 FROM identity.permission WHERE resource = 'sales-pricing-settings'));
SELECT pg_temp.expect_true('G2 no role holds a grant of sales-pricing-settings',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.code LIKE 'sales-pricing-settings:%'));
SELECT pg_temp.expect_true('G3 the roles that held it moved their version (cached grants dropped)',
    (SELECT count(*) FROM identity.app_role WHERE code IN ('SALES_STAFF', 'SALES_MANAGER', 'SYSTEM_ADMIN')
        AND is_system AND version > 0) = 3);

ROLLBACK;
