-- =============================================================================
-- The permissions of the quote rework (2026-12-15, ADR-0021; plan THIET-KE-DU-LIEU f, task B1.2):
--
--   sales-cost-sheets      VIEW_PAGE, READ  Sales Manager, Accountant, Production Coordinator, System Admin
--                                           (the unit costs and the bands worked out from them, with their percents)
--                          CREATE           Accountant, System Admin (a new sheet, "extend the cost", several SKUs)
--   sales-margin-policies  VIEW_PAGE, READ  Sales Manager, Accountant, Production Coordinator, System Admin
--                          UPDATE           Sales Manager, System Admin (default, product type, SKU band, impact)
--   production-plate-sets  VIEW_PAGE, READ  Sales Manager, Accountant, Production Coordinator, System Admin
--                          UPDATE           Production Coordinator, System Admin (extend, remake cost, retire, move)
--   sales-cost-requests    READ             Sales Staff (their own customers, checked by the service), Sales Manager,
--                                           Accountant, System Admin
--                          CREATE, UPDATE   Sales Staff, Sales Manager, System Admin ("ask for a cost", cancel)
--   reporting-margins      VIEW_PAGE, READ  Sales Manager, Accountant, System Admin (the margin report)
--
-- Sales Staff hold neither the costs nor the percents: knowing a floor and the minimum percent gives the cost away
-- (KE-HOACH 3.9). The customer holds none of these.
--
-- sales-pricing-settings is NOT dropped here: PricingSettingController still serves the threshold until B2.3 and the
-- default plate fees until B2.5, which drops it with them (corrected plan, review finding 14).
--
-- The resources are declared in the code by declaration classes until their controllers exist (B2.0, B2.1, B2.1b,
-- B2.2, B4.x); a grant without an endpoint opens nothing. Every role that gained a grant advances app_role.version in
-- the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-cost-sheets:VIEW_PAGE', 'sales-cost-sheets', 'VIEW_PAGE',
        'Open the cost sheets and price bands page (ADR-0021)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-cost-sheets:READ', 'sales-cost-sheets', 'READ',
        'Read the unit costs of customers'' SKUs and the price bands worked out from them', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-cost-sheets:CREATE', 'sales-cost-sheets', 'CREATE',
        'Enter a cost sheet, extend one, enter those of several SKUs of a quote request', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-margin-policies:VIEW_PAGE', 'sales-margin-policies', 'VIEW_PAGE',
        'Open the margin policy page (ADR-0021)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-margin-policies:READ', 'sales-margin-policies', 'READ',
        'Read the markup pairs of the three layers, the policy settings and their history', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-margin-policies:UPDATE', 'sales-margin-policies', 'UPDATE',
        'Change the company default, a print product type''s pair or a SKU''s own band, and preview the impact',
        0, NOW(), 'flyway'),
       (gen_random_uuid(), 'production-plate-sets:VIEW_PAGE', 'production-plate-sets', 'VIEW_PAGE',
        'Open the plate sets page (ADR-0021)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'production-plate-sets:READ', 'production-plate-sets', 'READ',
        'Read the plate sets, their costs, keepers and history', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'production-plate-sets:UPDATE', 'production-plate-sets', 'UPDATE',
        'Extend, retire or move a plate set, enter a remake cost or correct a cost', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-cost-requests:READ', 'sales-cost-requests', 'READ',
        'Read the pricing requests waiting for a cost sheet', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-cost-requests:CREATE', 'sales-cost-requests', 'CREATE',
        'Ask the Accountant for the cost of a SKU', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-cost-requests:UPDATE', 'sales-cost-requests', 'UPDATE',
        'Cancel a pricing request, with a reason', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-margins:VIEW_PAGE', 'reporting-margins', 'VIEW_PAGE',
        'Open the margin report (ADR-0021)', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'reporting-margins:READ', 'reporting-margins', 'READ',
        'Read the margins of quotes and orders against their costs and bands, and the approvals below the floor',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('SALES_MANAGER', 'sales-cost-sheets:VIEW_PAGE'),
           ('SALES_MANAGER', 'sales-cost-sheets:READ'),
           ('ACCOUNTANT', 'sales-cost-sheets:VIEW_PAGE'),
           ('ACCOUNTANT', 'sales-cost-sheets:READ'),
           ('ACCOUNTANT', 'sales-cost-sheets:CREATE'),
           ('PRODUCTION_COORDINATOR', 'sales-cost-sheets:VIEW_PAGE'),
           ('PRODUCTION_COORDINATOR', 'sales-cost-sheets:READ'),
           ('SYSTEM_ADMIN', 'sales-cost-sheets:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'sales-cost-sheets:READ'),
           ('SYSTEM_ADMIN', 'sales-cost-sheets:CREATE'),

           ('SALES_MANAGER', 'sales-margin-policies:VIEW_PAGE'),
           ('SALES_MANAGER', 'sales-margin-policies:READ'),
           ('SALES_MANAGER', 'sales-margin-policies:UPDATE'),
           ('ACCOUNTANT', 'sales-margin-policies:VIEW_PAGE'),
           ('ACCOUNTANT', 'sales-margin-policies:READ'),
           ('PRODUCTION_COORDINATOR', 'sales-margin-policies:VIEW_PAGE'),
           ('PRODUCTION_COORDINATOR', 'sales-margin-policies:READ'),
           ('SYSTEM_ADMIN', 'sales-margin-policies:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'sales-margin-policies:READ'),
           ('SYSTEM_ADMIN', 'sales-margin-policies:UPDATE'),

           ('SALES_MANAGER', 'production-plate-sets:VIEW_PAGE'),
           ('SALES_MANAGER', 'production-plate-sets:READ'),
           ('ACCOUNTANT', 'production-plate-sets:VIEW_PAGE'),
           ('ACCOUNTANT', 'production-plate-sets:READ'),
           ('PRODUCTION_COORDINATOR', 'production-plate-sets:VIEW_PAGE'),
           ('PRODUCTION_COORDINATOR', 'production-plate-sets:READ'),
           ('PRODUCTION_COORDINATOR', 'production-plate-sets:UPDATE'),
           ('SYSTEM_ADMIN', 'production-plate-sets:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'production-plate-sets:READ'),
           ('SYSTEM_ADMIN', 'production-plate-sets:UPDATE'),

           ('SALES_STAFF', 'sales-cost-requests:READ'),
           ('SALES_STAFF', 'sales-cost-requests:CREATE'),
           ('SALES_STAFF', 'sales-cost-requests:UPDATE'),
           ('SALES_MANAGER', 'sales-cost-requests:READ'),
           ('SALES_MANAGER', 'sales-cost-requests:CREATE'),
           ('SALES_MANAGER', 'sales-cost-requests:UPDATE'),
           ('ACCOUNTANT', 'sales-cost-requests:READ'),
           ('SYSTEM_ADMIN', 'sales-cost-requests:READ'),
           ('SYSTEM_ADMIN', 'sales-cost-requests:CREATE'),
           ('SYSTEM_ADMIN', 'sales-cost-requests:UPDATE'),

           ('SALES_MANAGER', 'reporting-margins:VIEW_PAGE'),
           ('SALES_MANAGER', 'reporting-margins:READ'),
           ('ACCOUNTANT', 'reporting-margins:VIEW_PAGE'),
           ('ACCOUNTANT', 'reporting-margins:READ'),
           ('SYSTEM_ADMIN', 'reporting-margins:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'reporting-margins:READ')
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
