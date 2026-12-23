-- =============================================================================
-- sales-plate-prices: the plate price list (owner decision 2026-12-23).
--
--   VIEW_PAGE, READ  Sales Staff, Sales Manager, Production Coordinator, Accountant, System Admin
--   UPDATE           Sales Manager, System Admin - the prices, and a plate set's cost corrected by hand, which was the
--                    Production Coordinator's (production-plate-sets:UPDATE) until now
--
-- Every role that gained a grant advances app_role.version in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-plate-prices:VIEW_PAGE', 'sales-plate-prices', 'VIEW_PAGE',
        'Open the plate price list page', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-plate-prices:READ', 'sales-plate-prices', 'READ',
        'Read the price of one plate by print method and print product type, and its history', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-plate-prices:UPDATE', 'sales-plate-prices', 'UPDATE',
        'Set or remove a plate price, or correct a plate set''s cost by hand', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    SELECT r.code, p.code
      FROM (VALUES ('SALES_STAFF'), ('SALES_MANAGER'), ('PRODUCTION_COORDINATOR'), ('ACCOUNTANT'),
                   ('SYSTEM_ADMIN')) r (code)
     CROSS JOIN (VALUES ('sales-plate-prices:VIEW_PAGE'), ('sales-plate-prices:READ')) p (code)
    UNION ALL
    VALUES ('SALES_MANAGER', 'sales-plate-prices:UPDATE'), ('SYSTEM_ADMIN', 'sales-plate-prices:UPDATE')
), granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM grantee g
      JOIN identity.app_role r ON r.code = g.role_code
      JOIN identity.permission p ON p.code = g.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT role_id FROM granted);
