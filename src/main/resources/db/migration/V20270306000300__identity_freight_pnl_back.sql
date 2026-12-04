-- The freight P&L comes back (owner decision 2026-12-04): V20270206000140 removed reporting-freight-pnl with the
-- freight overrun reviews; the shipping fee priced from the vehicle budget (pricing plan 2026-12-03 section 5) made
-- its figures real again - one order's freight margin (GET /api/v1/orders/{orderId}/freight-margin) and the period
-- report (GET /api/v1/reports/freight-pnl). Seeded as V20270204000130 had it: the page and the figures for the Sales
-- Manager, the accountant and the administrator; not Sales, who price with the vehicle budget
-- (sales-freight-budget-settings:READ) but do not read what carriage earned.
-- Each role granted moves its version in this file, so its holders get the grant at once (CLAUDE.md §5).

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'reporting-freight-pnl:VIEW_PAGE', 'reporting-freight-pnl', 'VIEW_PAGE',
        'Freight P&L page (VC-15)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-freight-pnl:READ', 'reporting-freight-pnl', 'READ',
        'Freight P&L figures: an order''s freight margin and the period report (VC-15)', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH wanted (role_id, permission_code) AS (
    SELECT r.id, g.permission_code
      FROM (VALUES ('SALES_MANAGER', 'reporting-freight-pnl:VIEW_PAGE'),
                   ('ACCOUNTANT',    'reporting-freight-pnl:VIEW_PAGE'),
                   ('SYSTEM_ADMIN',  'reporting-freight-pnl:VIEW_PAGE'),
                   ('SALES_MANAGER', 'reporting-freight-pnl:READ'),
                   ('ACCOUNTANT',    'reporting-freight-pnl:READ'),
                   ('SYSTEM_ADMIN',  'reporting-freight-pnl:READ')) AS g (role_code, permission_code)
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
