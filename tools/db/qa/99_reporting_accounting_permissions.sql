-- =============================================================================
-- Checks of the accounting report permission (V20270318005400; owner decision 2026-12-05): the K6/K7 reports under
-- /api/v1/reports/accounting answer reporting-accounting, held by the accountant, the Sales Manager and the System
-- Admin only - not by Sales staff, who keep reading the receivables screen. Needs the demo seed. Rolled back at the end.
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

SELECT pg_temp.expect_true('RA1 reporting-accounting has exactly EXPORT, READ and VIEW_PAGE',
    (SELECT array_agg(action::text ORDER BY action::text) FROM identity.permission
      WHERE resource = 'reporting-accounting') = ARRAY['EXPORT', 'READ', 'VIEW_PAGE']);
SELECT pg_temp.expect_true('RA2 each action is held by exactly the accountant, the Sales Manager and the System Admin',
    NOT EXISTS (SELECT 1 FROM identity.permission p
                 WHERE p.resource = 'reporting-accounting'
                   AND (SELECT array_agg(r.code::text ORDER BY r.code::text) FROM identity.role_permission rp
                          JOIN identity.app_role r ON r.id = rp.role_id
                         WHERE rp.permission_id = p.id)
                       IS DISTINCT FROM ARRAY['ACCOUNTANT', 'SALES_MANAGER', 'SYSTEM_ADMIN']));
SELECT pg_temp.expect_true('RA3 Sales staff still read the receivables screen',
    EXISTS (SELECT 1 FROM identity.role_permission rp
              JOIN identity.app_role r ON r.id = rp.role_id
              JOIN identity.permission p ON p.id = rp.permission_id
             WHERE r.code = 'SALES_STAFF' AND p.code = 'reporting-receivables:READ'));
SELECT pg_temp.expect_true('RA4 the System Admin still holds every permission row (00 §2.5.3)',
    NOT EXISTS (SELECT 1 FROM identity.permission p
                 WHERE NOT EXISTS (SELECT 1 FROM identity.role_permission rp
                                     JOIN identity.app_role r ON r.id = rp.role_id
                                    WHERE r.code = 'SYSTEM_ADMIN' AND rp.permission_id = p.id)));

ROLLBACK;
