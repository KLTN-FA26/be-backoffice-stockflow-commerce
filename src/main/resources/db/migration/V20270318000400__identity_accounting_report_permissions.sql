-- =============================================================================
-- K6/K7 accounting reports (owner decision 2026-12-05): the cash-flow home, the receipts book, the customer ledger and
-- the ageing (/api/v1/reports/accounting/**, with their Excel files) are the accountant's and the Sales Manager's.
-- They first reused reporting-receivables, which Sales staff hold for the receivables screen they follow their own
-- customers on; that screen keeps its grants, and the accounting reports get a resource of their own:
--
--   reporting-accounting (VIEW_PAGE, READ, EXPORT) - the accountant and the Sales Manager, all three.
--
-- System Admin holds every permission row (00 §2.5.3; SystemAdminRoleIntegrationTest), by the generic block at the
-- end. Sales staff and the customer get none. Nothing but the two permission tables and the versions is written.
--
-- Every role that gained a grant advances app_role.version in the same file (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'reporting-accounting:VIEW_PAGE', 'reporting-accounting', 'VIEW_PAGE',
        'Open the accounting reports: cash-flow home, receipts book, customer ledger, ageing (K6/K7)',
        0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-accounting:READ', 'reporting-accounting', 'READ',
        'Read the cash-flow home, the receipts book, a customer ledger and the ageing of receivables',
        0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-accounting:EXPORT', 'reporting-accounting', 'EXPORT',
        'Export the receipts book, a customer ledger or the ageing as an Excel file',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH wanted (role_code, permission_code) AS (
    VALUES ('ACCOUNTANT', 'reporting-accounting:VIEW_PAGE'),
           ('ACCOUNTANT', 'reporting-accounting:READ'),
           ('ACCOUNTANT', 'reporting-accounting:EXPORT'),
           ('SALES_MANAGER', 'reporting-accounting:VIEW_PAGE'),
           ('SALES_MANAGER', 'reporting-accounting:READ'),
           ('SALES_MANAGER', 'reporting-accounting:EXPORT')
), granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), role.id, permission.id, 0, NOW(), 'flyway'
      FROM wanted
      JOIN identity.app_role role ON role.code = wanted.role_code
      JOIN identity.permission permission ON permission.code = wanted.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);

-- System Admin holds every permission row (00 §2.5.3; SystemAdminRoleIntegrationTest).
WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), role.id, permission.id, 0, NOW(), 'flyway'
      FROM identity.app_role role
     CROSS JOIN identity.permission permission
     WHERE role.code = 'SYSTEM_ADMIN'
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
