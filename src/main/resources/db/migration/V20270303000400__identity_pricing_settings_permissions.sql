-- =============================================================================
-- The permissions of the pricing settings (pricing plan 2026-12-03 sections 1 and 3; owner decision Q6):
--
--   sales-pricing-settings:READ    SALES_STAFF, SALES_MANAGER, SYSTEM_ADMIN - Sales price against the threshold and the
--                                  default plate fees, so they read them and their change logs
--   sales-pricing-settings:UPDATE  SALES_MANAGER, SYSTEM_ADMIN - who keeps a parameter is not who uses it (as VC-14)
--
-- The shipping fee policy by distance band (section 2) keeps sales-freight-budget-settings (V20270204000130), as the
-- plan says: the Sales Manager changes it, Sales read it. The reference / floor price check of a draft quote line keeps
-- sales-quotes:READ. No customer holds any of these. Named roles are system roles, by code; every role that gained a
-- grant advances app_role.version once, in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-pricing-settings:READ', 'sales-pricing-settings', 'READ',
        'Read the price-approval threshold and the default plate fees, with their change logs', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-pricing-settings:UPDATE', 'sales-pricing-settings', 'UPDATE',
        'Change them, logged', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM (VALUES ('SALES_STAFF',   'sales-pricing-settings:READ'),
                   ('SALES_MANAGER', 'sales-pricing-settings:READ'),
                   ('SYSTEM_ADMIN',  'sales-pricing-settings:READ'),
                   ('SALES_MANAGER', 'sales-pricing-settings:UPDATE'),
                   ('SYSTEM_ADMIN',  'sales-pricing-settings:UPDATE')) AS g (role_code, permission_code)
      JOIN identity.app_role r ON r.code = g.role_code AND r.is_system
      JOIN identity.permission p ON p.code = g.permission_code
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
