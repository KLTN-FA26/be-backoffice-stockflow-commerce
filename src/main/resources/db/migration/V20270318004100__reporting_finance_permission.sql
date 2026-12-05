-- =============================================================================
-- The accountant's finance screens (owner decision 2026-12-05, "Duyệt màn tài chính": Tổng quan tài chính, the money
-- cells of Việc của bạn, Thanh toán theo hợp đồng and the lists behind every figure):
--
--   reporting-finance:VIEW_PAGE, :READ   ACCOUNTANT, SYSTEM_ADMIN
--
-- Named roles are system roles, by code (allowed in a migration; NoRoleNameAccessTest covers Java). No customer holds
-- it. Every role that gained a grant advances app_role.version once, in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'reporting-finance:VIEW_PAGE', 'reporting-finance', 'VIEW_PAGE',
        'Finance overview pages', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-finance:READ', 'reporting-finance', 'READ',
        'Finance figures and the rows behind them', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH wanted (role_id, permission_code) AS (
    SELECT r.id, g.permission_code
      FROM (VALUES ('ACCOUNTANT',   'reporting-finance:VIEW_PAGE'),
                   ('ACCOUNTANT',   'reporting-finance:READ'),
                   ('SYSTEM_ADMIN', 'reporting-finance:VIEW_PAGE'),
                   ('SYSTEM_ADMIN', 'reporting-finance:READ')) AS g (role_code, permission_code)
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
