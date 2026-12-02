-- =============================================================================
-- Checks of the role screens grants, wave 2 (V20270131000100; HOP-DONG-API-2 §B1.1): only the customer designs, Sales
-- lost the two writes; the roles whose grants changed moved their version. (The Sales shipping estimate this script
-- also checked was removed by V20270206000400; its absence is checked in 99_manual_shipping.) Rolled back at the end.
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

\echo '--- only the customer designs (KE-HOACH §0 Q11)'
SELECT pg_temp.expect_true('W2-3 Sales neither create nor edit designs',
    NOT 'SALES_STAFF' = ANY (pg_temp.holders('design-designs:CREATE'))
    AND NOT 'SALES_STAFF' = ANY (pg_temp.holders('design-designs:UPDATE')));
SELECT pg_temp.expect_true('W2-4 the customer and the admin keep both design writes',
    pg_temp.holders('design-designs:CREATE') @> ARRAY['CUSTOMER', 'SYSTEM_ADMIN']
    AND pg_temp.holders('design-designs:UPDATE') @> ARRAY['CUSTOMER', 'SYSTEM_ADMIN']);
SELECT pg_temp.expect_true('W2-5 Sales still read the designs a quote request is open on',
    'SALES_STAFF' = ANY (pg_temp.holders('design-designs:READ'))
    AND 'SALES_STAFF' = ANY (pg_temp.holders('design-designs:VIEW_PAGE')));

\echo '--- authorisation versions (ADR-0008)'
-- A fresh database keeps no "before": that each moved exactly once, and the others did not, is
-- RoleScreensW2PermissionsMigrationUpgradeTest's. Here: each was last stamped by a migration, after a version move.
SELECT pg_temp.expect_true('W2-6 the versions of SALES_STAFF, SALES_MANAGER and SYSTEM_ADMIN moved',
    (SELECT count(*) FROM identity.app_role
      WHERE code IN ('SALES_STAFF', 'SALES_MANAGER', 'SYSTEM_ADMIN') AND is_system
        AND version > 0 AND last_modified_by = 'flyway' AND last_modified_at IS NOT NULL) = 3);

ROLLBACK;
