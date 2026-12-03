-- =============================================================================
-- Internal questions of the chat (CHAT-HOP-DONG 2026-12-02 D4, §2.4): the person a conversation waits for answers a
-- question on its own page, without reading the conversation (kltn-docs 16 §2, 2026-11-29 kept).
--
--   chat-internal-requests:VIEW_PAGE, :READ, :UPDATE   SALES_STAFF, SALES_MANAGER, SYSTEM_ADMIN, ACCOUNTANT,
--                                                      WAREHOUSE_MANAGER, PRODUCTION_COORDINATOR
--
-- UPDATE is what makes someone askable (InternalRequests checks the permission, never a role name). CUSTOMER and
-- WAREHOUSE_STAFF get nothing; chat-conversations grants are unchanged - a consultee still reads no conversation.
-- Named roles are system roles, by code (allowed in a migration; NoRoleNameAccessTest covers Java). The roles that
-- gained grants advance app_role.version in the same file (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, version, created_at, created_by)
SELECT gen_random_uuid(), 'chat-internal-requests:' || a, 'chat-internal-requests', a, 0, NOW(), 'flyway'
  FROM unnest(ARRAY['VIEW_PAGE', 'READ', 'UPDATE']) AS a
ON CONFLICT (code) DO NOTHING;

INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
SELECT gen_random_uuid(), role.id, permission.id, 0, NOW(), 'flyway'
  FROM identity.app_role role
  JOIN identity.permission permission ON permission.resource = 'chat-internal-requests'
 WHERE role.code IN ('SALES_STAFF', 'SALES_MANAGER', 'SYSTEM_ADMIN', 'ACCOUNTANT', 'WAREHOUSE_MANAGER',
                     'PRODUCTION_COORDINATOR')
ON CONFLICT (role_id, permission_id) DO NOTHING;

-- ADR-0008: the grants' roles change generation in the same transaction.
UPDATE identity.app_role SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE code IN ('SALES_STAFF', 'SALES_MANAGER', 'SYSTEM_ADMIN', 'ACCOUNTANT', 'WAREHOUSE_MANAGER',
                'PRODUCTION_COORDINATOR');
