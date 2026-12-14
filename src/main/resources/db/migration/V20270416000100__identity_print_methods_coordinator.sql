-- =============================================================================
-- product-print-methods: the Production Coordinator now edits the print configuration too (owner decision
-- 2026-12-14). V20270410000300 gave the role VIEW_PAGE and READ only; this adds what the Sales Manager holds for
-- editing, CREATE and UPDATE. The read grants are repeated so the file stands on its own; ON CONFLICT keeps them once.
--
-- Every endpoint of the screen (print methods, impact, activation and deactivation, print product types, a variant's
-- manual type and its exceptions) is guarded by product-print-methods alone; the one lookup outside it, a variant,
-- is product-variants:READ, which the coordinator holds since V20261227000100. Nothing else is granted.
--
-- The role advances app_role.version in the same statement when it gained a grant (ADR-0008).
-- =============================================================================

WITH grantee (role_code, permission_code) AS (
    VALUES ('PRODUCTION_COORDINATOR', 'product-print-methods:VIEW_PAGE'),
           ('PRODUCTION_COORDINATOR', 'product-print-methods:READ'),
           ('PRODUCTION_COORDINATOR', 'product-print-methods:CREATE'),
           ('PRODUCTION_COORDINATOR', 'product-print-methods:UPDATE')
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
