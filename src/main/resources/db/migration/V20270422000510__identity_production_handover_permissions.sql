-- =============================================================================
-- production-handovers:CREATE - hand finished cartons over to the warehouse, and take a handover back before it is
-- counted: the Production Coordinator and System Admin. The warehouse does not hold it, and the coordinator does not
-- hold the counting of receipts, so the person who hands over is not the person who counts.
-- Both roles advance app_role.version (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'production-handovers:CREATE', 'production-handovers', 'CREATE',
        'Hand finished cartons over to the warehouse, or take a handover back', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM identity.app_role r, identity.permission p
     WHERE r.code IN ('PRODUCTION_COORDINATOR', 'SYSTEM_ADMIN') AND p.code = 'production-handovers:CREATE'
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT role_id FROM granted);
