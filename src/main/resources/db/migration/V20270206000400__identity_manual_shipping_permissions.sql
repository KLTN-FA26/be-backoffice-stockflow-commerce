-- Permissions of the removed features go and the manual tracking milestone gets its own (owner decision 2026-12-02;
-- kltn-docs 00, 09 §4.5): the carrier event error list, the delivery outcome file import, the freight overrun
-- reviews, the freight P&L report, the quote shipping estimate and its budget parameters, Goong's address suggestions.
-- Every role that held one - system or custom - loses it and moves its version, so holders lose it at once
-- (CLAUDE.md §5: moving the version is the invalidation). fulfillment-tracking-milestones:UPDATE is granted to the
-- warehouse manager and the administrator, the roles that record delivery outcomes.

WITH gone AS (
    DELETE FROM identity.role_permission rp
     USING identity.permission p
     WHERE rp.permission_id = p.id
       AND p.resource IN ('fulfillment-carrier-events', 'fulfillment-delivery-outcome-imports',
                          'fulfillment-freight-overruns', 'reporting-freight-pnl', 'sales-quote-shipping-estimates',
                          'sales-freight-budget-settings', 'address-suggestions')
    RETURNING rp.role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM gone);

DELETE FROM identity.permission
 WHERE resource IN ('fulfillment-carrier-events', 'fulfillment-delivery-outcome-imports', 'fulfillment-freight-overruns',
                    'reporting-freight-pnl', 'sales-quote-shipping-estimates', 'sales-freight-budget-settings',
                    'address-suggestions');

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'fulfillment-tracking-milestones:UPDATE', 'fulfillment-tracking-milestones', 'UPDATE',
        'Record a milestone of a vehicle that left: picked up, on its way (09 §4.5)', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM identity.app_role r
      JOIN identity.permission p ON p.code = 'fulfillment-tracking-milestones:UPDATE'
     WHERE r.code IN ('WAREHOUSE_MANAGER', 'SYSTEM_ADMIN') AND r.is_system
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
