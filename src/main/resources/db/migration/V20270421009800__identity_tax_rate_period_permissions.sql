-- =============================================================================
-- The VAT rate periods screen (owner 21/12/2026: "10% 8% có chỗ cấu hình, không fix cứng").
--
-- ordering.tax_rate_period (V20261120000200) already holds the temporary rates of a tax class, and what reads it
-- (TaxRates.onDay) is unchanged. Until now only a migration could write it; from here the Accountant keeps it:
--
--   sales-tax-rate-periods  VIEW_PAGE, READ               Accountant, System Admin
--                           CREATE, UPDATE, DELETE        Accountant, System Admin
--
-- Only a period that has not started (first day after today, Vietnam business day) is edited or removed: a quote,
-- contract or invoice already drawn at a rate keeps it. That rule is the service's (it depends on the clock); the
-- table keeps its own: one period per class and day (ex_tax_rate_period_overlap), first day <= last day,
-- 0 <= rate < 100. No column is added.
--
-- Every role that gained a grant advances app_role.version in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-tax-rate-periods:VIEW_PAGE', 'sales-tax-rate-periods', 'VIEW_PAGE',
        'Open the VAT rate periods page', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-tax-rate-periods:READ', 'sales-tax-rate-periods', 'READ',
        'Read the VAT rate of each tax class and its periods', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-tax-rate-periods:CREATE', 'sales-tax-rate-periods', 'CREATE',
        'Add a VAT rate period starting after today', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-tax-rate-periods:UPDATE', 'sales-tax-rate-periods', 'UPDATE',
        'Change a VAT rate period that has not started', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-tax-rate-periods:DELETE', 'sales-tax-rate-periods', 'DELETE',
        'Remove a VAT rate period that has not started', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('ACCOUNTANT', 'sales-tax-rate-periods:VIEW_PAGE'),
           ('ACCOUNTANT', 'sales-tax-rate-periods:READ'),
           ('ACCOUNTANT', 'sales-tax-rate-periods:CREATE'),
           ('ACCOUNTANT', 'sales-tax-rate-periods:UPDATE'),
           ('ACCOUNTANT', 'sales-tax-rate-periods:DELETE'),
           ('SYSTEM_ADMIN', 'sales-tax-rate-periods:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'sales-tax-rate-periods:READ'),
           ('SYSTEM_ADMIN', 'sales-tax-rate-periods:CREATE'),
           ('SYSTEM_ADMIN', 'sales-tax-rate-periods:UPDATE'),
           ('SYSTEM_ADMIN', 'sales-tax-rate-periods:DELETE')
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM grantee g
      JOIN identity.app_role r ON r.code = g.role_code
      JOIN identity.permission p ON p.code = g.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
