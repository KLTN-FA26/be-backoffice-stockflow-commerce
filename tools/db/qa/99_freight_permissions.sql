-- =============================================================================
-- Checks of the freight permissions (V20270204000130; HOP-DONG-API §2.1): the eight codes exist; each is held by
-- exactly the roles the plan names - by code for the named system roles, by what they already hold for the two granted
-- by join (whoever plans loads reads the consolidation switch, VC-13; whoever books a vehicle reads the overrun
-- requests, VC-12); no customer holds any; every role that gained one moved its authorisation version (ADR-0008).
-- Rolled back at the end.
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

-- The system roles holding a code, by role code, sorted.
CREATE FUNCTION pg_temp.holders(code TEXT) RETURNS TEXT[] LANGUAGE sql AS $$
    SELECT coalesce(array_agg(r.code::text ORDER BY r.code), ARRAY[]::TEXT[])
      FROM identity.role_permission rp
      JOIN identity.app_role r ON r.id = rp.role_id
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = $1 AND r.is_system
$$;

-- Every role (system or not) holding a code.
CREATE FUNCTION pg_temp.holder_ids(code TEXT) RETURNS SETOF UUID LANGUAGE sql AS $$
    SELECT rp.role_id
      FROM identity.role_permission rp
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = $1
$$;

-- Whether two sets of role ids are the same.
CREATE FUNCTION pg_temp.same_roles(a UUID[], b UUID[]) RETURNS BOOLEAN LANGUAGE sql AS $$
    SELECT NOT EXISTS (SELECT unnest(a) EXCEPT SELECT unnest(b))
       AND NOT EXISTS (SELECT unnest(b) EXCEPT SELECT unnest(a))
$$;

\echo '--- the eight codes'
SELECT pg_temp.expect_true('P1 the eight codes exist, each with its resource and action',
    (SELECT count(*) FROM identity.permission
      WHERE (code, resource, action) IN (
            ('sales-freight-budget-settings:READ', 'sales-freight-budget-settings', 'READ'),
            ('sales-freight-budget-settings:UPDATE', 'sales-freight-budget-settings', 'UPDATE'),
            ('fulfillment-consolidation-settings:READ', 'fulfillment-consolidation-settings', 'READ'),
            ('fulfillment-consolidation-settings:UPDATE', 'fulfillment-consolidation-settings', 'UPDATE'),
            ('fulfillment-freight-overruns:READ', 'fulfillment-freight-overruns', 'READ'),
            ('fulfillment-freight-overruns:APPROVE', 'fulfillment-freight-overruns', 'APPROVE'),
            ('reporting-freight-pnl:VIEW_PAGE', 'reporting-freight-pnl', 'VIEW_PAGE'),
            ('reporting-freight-pnl:READ', 'reporting-freight-pnl', 'READ'))) = 8);

\echo '--- who holds them, named roles (VC-12, VC-13, VC-14, VC-15)'
SELECT pg_temp.expect_true('P2 Sales read the budget parameters; the Sales Manager and the admin change them',
    pg_temp.holders('sales-freight-budget-settings:READ') = ARRAY['SALES_MANAGER', 'SALES_STAFF', 'SYSTEM_ADMIN']
    AND pg_temp.holders('sales-freight-budget-settings:UPDATE') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('P3 only the admin switches consolidation',
    pg_temp.holders('fulfillment-consolidation-settings:UPDATE') = ARRAY['SYSTEM_ADMIN']
    AND NOT EXISTS (SELECT 1 FROM pg_temp.holder_ids('fulfillment-consolidation-settings:UPDATE') h
                      JOIN identity.app_role r ON r.id = h WHERE NOT r.is_system));
SELECT pg_temp.expect_true('P4 the Sales Manager and the admin approve overruns',
    pg_temp.holders('fulfillment-freight-overruns:APPROVE') = ARRAY['SALES_MANAGER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('P5 the Sales Manager, the Accountant and the admin read the freight P&L',
    pg_temp.holders('reporting-freight-pnl:VIEW_PAGE') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('reporting-freight-pnl:READ') = ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SYSTEM_ADMIN']);

\echo '--- who holds them, by join'
SELECT pg_temp.expect_true('P6 the switch is read by whoever plans loads, the Sales Manager and the admin',
    pg_temp.same_roles(
        ARRAY(SELECT pg_temp.holder_ids('fulfillment-consolidation-settings:READ')),
        ARRAY(SELECT pg_temp.holder_ids('fulfillment-load-plans:CREATE')
              UNION SELECT pg_temp.holder_ids('fulfillment-load-plans:UPDATE')
              UNION SELECT id FROM identity.app_role WHERE code IN ('SALES_MANAGER', 'SYSTEM_ADMIN') AND is_system)));
SELECT pg_temp.expect_true('P7 overrun requests are read by whoever books a vehicle, the Sales Manager and the admin',
    pg_temp.same_roles(
        ARRAY(SELECT pg_temp.holder_ids('fulfillment-freight-overruns:READ')),
        ARRAY(SELECT pg_temp.holder_ids('fulfillment-dispatch:UPDATE')
              UNION SELECT id FROM identity.app_role WHERE code IN ('SALES_MANAGER', 'SYSTEM_ADMIN') AND is_system)));
SELECT pg_temp.expect_true('P8 the warehouse roles that book and plan are among them',
    pg_temp.holders('fulfillment-freight-overruns:READ') @> ARRAY['WAREHOUSE_MANAGER']
    AND pg_temp.holders('fulfillment-consolidation-settings:READ') @> ARRAY['WAREHOUSE_MANAGER']);

\echo '--- never the customer'
SELECT pg_temp.expect_true('P9 no customer role holds any of the eight',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE r.code = 'CUSTOMER'
                   AND p.resource IN ('sales-freight-budget-settings', 'fulfillment-consolidation-settings',
                                      'fulfillment-freight-overruns', 'reporting-freight-pnl')));

\echo '--- authorisation versions (ADR-0008)'
-- A fresh database keeps no "before": that each holder moved is visible as a version above 0 last stamped by a
-- migration. Every role holding one of the eight was granted it by V20270204000130.
SELECT pg_temp.expect_true('P10 every role holding one of the eight moved its version',
    NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                  JOIN identity.app_role r ON r.id = rp.role_id
                  JOIN identity.permission p ON p.id = rp.permission_id
                 WHERE p.resource IN ('sales-freight-budget-settings', 'fulfillment-consolidation-settings',
                                      'fulfillment-freight-overruns', 'reporting-freight-pnl')
                   AND (r.version < 1 OR r.last_modified_at IS NULL)));

ROLLBACK;
