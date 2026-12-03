-- =============================================================================
-- Reassigning an in-progress carton-check session (kltn-docs 08 BR-12, owner decision 2026-12-02): the warehouse
-- manager hands a session that is IN_PROGRESS to another warehouse staff member of the warehouse.
--
--   fulfillment-packing-assignment:UPDATE   WAREHOUSE_MANAGER, SYSTEM_ADMIN - the manager's, as working another
--                                           packer's session already is (fulfillment-packing:APPROVE)
--
-- Named system roles by code (allowed in a migration; NoRoleNameAccessTest covers Java). Every role that gained the
-- grant advances app_role.version once, in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'fulfillment-packing-assignment:UPDATE', 'fulfillment-packing-assignment', 'UPDATE',
        'Hand an in-progress carton-check session to another warehouse staff member (08 BR-12)', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH wanted (role_code, permission_code) AS (
    VALUES ('WAREHOUSE_MANAGER', 'fulfillment-packing-assignment:UPDATE'),
           ('SYSTEM_ADMIN',      'fulfillment-packing-assignment:UPDATE')
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM wanted w
      JOIN identity.app_role r ON r.code = w.role_code AND r.is_system
      JOIN identity.permission p ON p.code = w.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
