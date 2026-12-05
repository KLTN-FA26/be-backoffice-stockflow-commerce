-- =============================================================================
-- The Sales Manager reads the finance overview (owner decision 2026-12-05, option A of the finance comparison: the
-- accountant's finance screens of V20270318004100 are the only finance screens, and the Sales Manager, who was to read
-- the cash-flow home and the accounting reports this replaces, reads them):
--
--   reporting-finance:VIEW_PAGE, :READ   + SALES_MANAGER   (ACCOUNTANT and SYSTEM_ADMIN keep theirs)
--
-- Only adds: no grant is taken from anyone. The bank ledger (payment-bank-ledger) stays the accountant's and the
-- administrator's. The role that gained a grant advances app_role.version once, in the same statement (ADR-0008).
-- =============================================================================

WITH wanted (role_id, permission_code) AS (
    SELECT r.id, g.permission_code
      FROM (VALUES ('SALES_MANAGER', 'reporting-finance:VIEW_PAGE'),
                   ('SALES_MANAGER', 'reporting-finance:READ')) AS g (role_code, permission_code)
      JOIN identity.app_role r ON r.code = g.role_code AND r.is_system
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), w.role_id, p.id, 0, NOW(), 'flyway'
      FROM wanted w
      JOIN identity.permission p ON p.code = w.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
