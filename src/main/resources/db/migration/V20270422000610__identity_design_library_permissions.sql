-- =============================================================================
-- design-library: the back office page that keeps the studio's backgrounds and elements (kltn-docs 12 §4.13 step 43).
--
--   VIEW_PAGE, READ, CREATE, UPDATE, DELETE   the Sales Manager and the System Admin.
--
-- Nobody else: a customer's studio reads the shown items under design-designs:READ, which it already holds. DELETE is
-- real here - a design keeps its own copy of what it used (BR-27).
--
-- Every role that gained a grant advances app_role.version in the same file (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'design-library:VIEW_PAGE', 'design-library', 'VIEW_PAGE',
        'Open the design library page (kltn-docs 12 §4.13)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'design-library:READ', 'design-library', 'READ',
        'Read the library''s items, hidden ones included, their groups and their source files', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'design-library:CREATE', 'design-library', 'CREATE',
        'Add an item from an SVG file, or a group', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'design-library:UPDATE', 'design-library', 'UPDATE',
        'Rename, move, show, hide or give an item another file; rename or order a group', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'design-library:DELETE', 'design-library', 'DELETE',
        'Delete an item and its file', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    SELECT r.role_code, p.permission_code
      FROM (VALUES ('SALES_MANAGER'), ('SYSTEM_ADMIN')) AS r (role_code)
     CROSS JOIN (VALUES ('design-library:VIEW_PAGE'), ('design-library:READ'), ('design-library:CREATE'),
                        ('design-library:UPDATE'), ('design-library:DELETE')) AS p (permission_code)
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
