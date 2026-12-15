-- =============================================================================
-- product-print-methods: the print configuration screen - print methods, print product types, the matrix, a
-- variant's exceptions and manual type, and their history (design-3d-print plan §3.5; data design 1-C, owner answer
-- Q2, which may still change).
--
--   VIEW_PAGE, READ, CREATE, UPDATE  the Sales Manager and the System Admin, who keep the configuration;
--   VIEW_PAGE, READ                  the Production Coordinator (reviews designs against it) and Sales Staff (answer
--                                    customers about it).
--
-- Named role by role: no existing permission has exactly these holders to mirror from. Nothing is ever deleted
-- (configuration goes INACTIVE), so there is no DELETE.
--
-- Every role that gained a grant advances app_role.version in the same file (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'product-print-methods:VIEW_PAGE', 'product-print-methods', 'VIEW_PAGE',
        'Open the print configuration page (design-3d-print plan §3.5)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'product-print-methods:READ', 'product-print-methods', 'READ',
        'Read the print methods, product types, matrix, variant exceptions and their history', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'product-print-methods:CREATE', 'product-print-methods', 'CREATE',
        'Add a print method, a print product type, a matrix cell or a variant exception', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'product-print-methods:UPDATE', 'product-print-methods', 'UPDATE',
        'Change, switch on or off the print configuration and put a variant in a print product type',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('SALES_MANAGER', 'product-print-methods:VIEW_PAGE'),
           ('SALES_MANAGER', 'product-print-methods:READ'),
           ('SALES_MANAGER', 'product-print-methods:CREATE'),
           ('SALES_MANAGER', 'product-print-methods:UPDATE'),
           ('SYSTEM_ADMIN', 'product-print-methods:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'product-print-methods:READ'),
           ('SYSTEM_ADMIN', 'product-print-methods:CREATE'),
           ('SYSTEM_ADMIN', 'product-print-methods:UPDATE'),
           ('PRODUCTION_COORDINATOR', 'product-print-methods:VIEW_PAGE'),
           ('PRODUCTION_COORDINATOR', 'product-print-methods:READ'),
           ('SALES_STAFF', 'product-print-methods:VIEW_PAGE'),
           ('SALES_STAFF', 'product-print-methods:READ')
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
