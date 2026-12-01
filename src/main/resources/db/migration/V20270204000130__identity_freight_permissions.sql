-- =============================================================================
-- The permissions of the shipping fee from the vehicle budget (shipping fee plan 2026-12-01, HOP-DONG-API §2.1), all
-- in one file so that the declarations, the guards and the grants land together:
--
--   sales-freight-budget-settings:READ        VC-14  SALES_STAFF, SALES_MANAGER, SYSTEM_ADMIN - Sales read the
--                                                    contingency and the threshold their estimates use
--   sales-freight-budget-settings:UPDATE      VC-14  SALES_MANAGER, SYSTEM_ADMIN - who keeps them is not who uses them
--   fulfillment-consolidation-settings:READ   VC-13  every role holding fulfillment-load-plans:CREATE or :UPDATE (by
--                                                    join, not by name: whoever plans loads sees the rule they plan
--                                                    under), SALES_MANAGER, SYSTEM_ADMIN
--   fulfillment-consolidation-settings:UPDATE VC-13  SYSTEM_ADMIN - the switch is the Admin's
--   fulfillment-freight-overruns:READ         VC-12  SALES_MANAGER, SYSTEM_ADMIN, every role holding
--                                                    fulfillment-dispatch:UPDATE (by join: whoever books a vehicle
--                                                    follows the request they made)
--   fulfillment-freight-overruns:APPROVE      VC-12  SALES_MANAGER, SYSTEM_ADMIN - the Sales Manager approves a price
--                                                    over the trip budget (the System Admin holds every permission,
--                                                    00 §2.5.3; four eyes is the review's own rule)
--   reporting-freight-pnl:VIEW_PAGE, :READ    VC-15  SALES_MANAGER, ACCOUNTANT, SYSTEM_ADMIN
--
-- Named roles are system roles, by code (allowed in a migration; NoRoleNameAccessTest covers Java). Asking for an
-- overrun approval and booking keep fulfillment-dispatch:UPDATE; adding an address on a quote keeps
-- customer-addresses:CREATE; the budget estimate keeps sales-quote-shipping-estimates:CREATE/READ. No customer holds
-- any of these. Every role that gained a grant advances app_role.version once, in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-freight-budget-settings:READ', 'sales-freight-budget-settings', 'READ',
        'Read the contingency and overrun threshold (VC-14)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-freight-budget-settings:UPDATE', 'sales-freight-budget-settings', 'UPDATE',
        'Change them, logged (VC-14)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'fulfillment-consolidation-settings:READ', 'fulfillment-consolidation-settings', 'READ',
        'Whether orders may share a vehicle (VC-13)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'fulfillment-consolidation-settings:UPDATE', 'fulfillment-consolidation-settings', 'UPDATE',
        'Switch it, logged (VC-13)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'fulfillment-freight-overruns:READ', 'fulfillment-freight-overruns', 'READ',
        'Freight overrun requests (VC-12)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'fulfillment-freight-overruns:APPROVE', 'fulfillment-freight-overruns', 'APPROVE',
        'Approve or reject them (VC-12)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-freight-pnl:VIEW_PAGE', 'reporting-freight-pnl', 'VIEW_PAGE',
        'Freight P&L page (VC-15)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-freight-pnl:READ', 'reporting-freight-pnl', 'READ',
        'Freight P&L figures (VC-15)', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH wanted (role_id, permission_code) AS (
    -- named system roles
    SELECT r.id, g.permission_code
      FROM (VALUES ('SALES_STAFF',   'sales-freight-budget-settings:READ'),
                   ('SALES_MANAGER', 'sales-freight-budget-settings:READ'),
                   ('SYSTEM_ADMIN',  'sales-freight-budget-settings:READ'),
                   ('SALES_MANAGER', 'sales-freight-budget-settings:UPDATE'),
                   ('SYSTEM_ADMIN',  'sales-freight-budget-settings:UPDATE'),
                   ('SALES_MANAGER', 'fulfillment-consolidation-settings:READ'),
                   ('SYSTEM_ADMIN',  'fulfillment-consolidation-settings:READ'),
                   ('SYSTEM_ADMIN',  'fulfillment-consolidation-settings:UPDATE'),
                   ('SALES_MANAGER', 'fulfillment-freight-overruns:READ'),
                   ('SYSTEM_ADMIN',  'fulfillment-freight-overruns:READ'),
                   ('SALES_MANAGER', 'fulfillment-freight-overruns:APPROVE'),
                   ('SYSTEM_ADMIN',  'fulfillment-freight-overruns:APPROVE'),
                   ('SALES_MANAGER', 'reporting-freight-pnl:VIEW_PAGE'),
                   ('ACCOUNTANT',    'reporting-freight-pnl:VIEW_PAGE'),
                   ('SYSTEM_ADMIN',  'reporting-freight-pnl:VIEW_PAGE'),
                   ('SALES_MANAGER', 'reporting-freight-pnl:READ'),
                   ('ACCOUNTANT',    'reporting-freight-pnl:READ'),
                   ('SYSTEM_ADMIN',  'reporting-freight-pnl:READ')) AS g (role_code, permission_code)
      JOIN identity.app_role r ON r.code = g.role_code AND r.is_system
    UNION
    -- whoever plans loads sees the switch they plan under (VC-13)
    SELECT DISTINCT rp.role_id, 'fulfillment-consolidation-settings:READ'
      FROM identity.role_permission rp
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code IN ('fulfillment-load-plans:CREATE', 'fulfillment-load-plans:UPDATE')
    UNION
    -- whoever books a vehicle follows the overrun requests (VC-12)
    SELECT DISTINCT rp.role_id, 'fulfillment-freight-overruns:READ'
      FROM identity.role_permission rp
      JOIN identity.permission p ON p.id = rp.permission_id
     WHERE p.code = 'fulfillment-dispatch:UPDATE'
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
