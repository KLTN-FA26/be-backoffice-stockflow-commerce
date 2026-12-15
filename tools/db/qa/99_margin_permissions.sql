-- =============================================================================
-- Checks of the quote rework's grants (ADR-0021; V20270420000400__identity_margin_permissions): who holds the costs,
-- the margin policy, the plate sets, the pricing requests and the margin report - Sales Staff never the costs nor the
-- percents, the customer none of them - and that the roles that gained grants moved their version. Rolled back.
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

CREATE FUNCTION pg_temp.holders(code TEXT) RETURNS TEXT[] LANGUAGE sql AS $$
    SELECT coalesce(array_agg(r.code::text ORDER BY r.code), ARRAY[]::TEXT[])
      FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = $1 AND r.is_system
$$;

SELECT pg_temp.expect_true('MP1 the costs are read by the Sales Manager, the Accountant, the coordinator, the admin',
    pg_temp.holders('sales-cost-sheets:VIEW_PAGE')
        = ARRAY['ACCOUNTANT', 'PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('sales-cost-sheets:READ')
        = ARRAY['ACCOUNTANT', 'PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('MP2 the costs are entered by the Accountant (and the admin)',
    pg_temp.holders('sales-cost-sheets:CREATE') = ARRAY['ACCOUNTANT', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('MP3 the margin policy is read as the costs are, changed by the Sales Manager',
    pg_temp.holders('sales-margin-policies:VIEW_PAGE')
        = ARRAY['ACCOUNTANT', 'PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('sales-margin-policies:READ')
        = ARRAY['ACCOUNTANT', 'PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('sales-margin-policies:UPDATE') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('MP4 the plate sets are read as the costs are, kept by the coordinator',
    pg_temp.holders('production-plate-sets:VIEW_PAGE')
        = ARRAY['ACCOUNTANT', 'PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('production-plate-sets:READ')
        = ARRAY['ACCOUNTANT', 'PRODUCTION_COORDINATOR', 'SALES_MANAGER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('production-plate-sets:UPDATE') = ARRAY['PRODUCTION_COORDINATOR', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('MP5 Sales ask for and cancel pricing requests; the Accountant reads them',
    pg_temp.holders('sales-cost-requests:READ') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']
    AND pg_temp.holders('sales-cost-requests:CREATE') = ARRAY['SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']
    AND pg_temp.holders('sales-cost-requests:UPDATE') = ARRAY['SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('MP6 the margin report is the Sales Manager''s, the Accountant''s and the admin''s',
    pg_temp.holders('reporting-margins:VIEW_PAGE') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('reporting-margins:READ') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('MP7 Sales Staff hold neither the costs, the percents, the plate sets nor the report',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE r.code = 'SALES_STAFF' AND p.resource IN ('sales-cost-sheets', 'sales-margin-policies',
                                                                 'production-plate-sets', 'reporting-margins')));
SELECT pg_temp.expect_true('MP8 the customer holds none of the five resources',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE r.code = 'CUSTOMER' AND p.resource IN ('sales-cost-sheets', 'sales-margin-policies',
                     'production-plate-sets', 'sales-cost-requests', 'reporting-margins')));
SELECT pg_temp.expect_true('MP9 sales-pricing-settings is gone with B2.5 (V20270420002110)',
    NOT EXISTS (SELECT 1 FROM identity.permission WHERE resource = 'sales-pricing-settings'));
-- A fresh database keeps no "before"; here: each role that gained a grant was last stamped by a migration.
SELECT pg_temp.expect_true('MP10 the versions of the five roles that gained grants moved',
    (SELECT count(*) FROM identity.app_role
      WHERE code IN ('SALES_STAFF', 'SALES_MANAGER', 'ACCOUNTANT', 'PRODUCTION_COORDINATOR', 'SYSTEM_ADMIN')
        AND is_system AND version > 0 AND last_modified_by = 'flyway' AND last_modified_at IS NOT NULL) = 5);

ROLLBACK;
