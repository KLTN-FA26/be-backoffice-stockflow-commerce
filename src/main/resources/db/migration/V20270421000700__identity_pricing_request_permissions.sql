-- =============================================================================
-- The permissions of pricing requests (quote rework 2026-12-18; THIET-KE-BE §2 L0; owner 20/12):
--
--   sales-pricing-requests     VIEW_PAGE, READ  Sales Staff (their own customers, checked by the service), Sales
--                                               Manager, Production Coordinator, Accountant, System Admin
--                              CREATE, UPDATE   Sales Staff, Sales Manager, System Admin (confirm, revise; cancel)
--   production-pricing-routes  VIEW_PAGE, READ  Production Coordinator, Accountant, System Admin (the coordinator's
--                                               queue, the costing facts with the producers and warehouses)
--                              UPDATE           Production Coordinator, System Admin (confirm feasible, return)
--
-- The resource keeps its name from the routing step the feasibility confirmation replaced (owner 20/12: no producer and
-- no warehouse is chosen for a request). Costing reuses sales-cost-sheets (READ: the costs; CREATE: enter costs, return
-- from costing, extend). No Sales role holds production-pricing-routes: Sales never learn which producers print a
-- customer's goods (B6, V20270130000100).
--
-- The resources are declared in the code by declaration classes until their controllers exist (L1, L3); a grant
-- without an endpoint opens nothing. Every role that gained a grant advances app_role.version (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-pricing-requests:VIEW_PAGE', 'sales-pricing-requests', 'VIEW_PAGE',
        'Open the pricing requests page', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-pricing-requests:READ', 'sales-pricing-requests', 'READ',
        'Read pricing requests: lines, batches, delivery address, status', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-pricing-requests:CREATE', 'sales-pricing-requests', 'CREATE',
        'Confirm a customer''s pricing request or a revision of it', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-pricing-requests:UPDATE', 'sales-pricing-requests', 'UPDATE',
        'Cancel a pricing request, with a reason', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'production-pricing-routes:VIEW_PAGE', 'production-pricing-routes', 'VIEW_PAGE',
        'Open the coordinator''s queue of pricing requests to confirm', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'production-pricing-routes:READ', 'production-pricing-routes', 'READ',
        'Read the costing facts of pricing requests, with the producers and warehouses', 0, NOW(), 'flyway'),
       (gen_random_uuid(), 'production-pricing-routes:UPDATE', 'production-pricing-routes', 'UPDATE',
        'Confirm a pricing request can be delivered on schedule, or return it to Sales', 0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('SALES_STAFF', 'sales-pricing-requests:VIEW_PAGE'),
           ('SALES_STAFF', 'sales-pricing-requests:READ'),
           ('SALES_STAFF', 'sales-pricing-requests:CREATE'),
           ('SALES_STAFF', 'sales-pricing-requests:UPDATE'),
           ('SALES_MANAGER', 'sales-pricing-requests:VIEW_PAGE'),
           ('SALES_MANAGER', 'sales-pricing-requests:READ'),
           ('SALES_MANAGER', 'sales-pricing-requests:CREATE'),
           ('SALES_MANAGER', 'sales-pricing-requests:UPDATE'),
           ('PRODUCTION_COORDINATOR', 'sales-pricing-requests:VIEW_PAGE'),
           ('PRODUCTION_COORDINATOR', 'sales-pricing-requests:READ'),
           ('ACCOUNTANT', 'sales-pricing-requests:VIEW_PAGE'),
           ('ACCOUNTANT', 'sales-pricing-requests:READ'),
           ('SYSTEM_ADMIN', 'sales-pricing-requests:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'sales-pricing-requests:READ'),
           ('SYSTEM_ADMIN', 'sales-pricing-requests:CREATE'),
           ('SYSTEM_ADMIN', 'sales-pricing-requests:UPDATE'),

           ('PRODUCTION_COORDINATOR', 'production-pricing-routes:VIEW_PAGE'),
           ('PRODUCTION_COORDINATOR', 'production-pricing-routes:READ'),
           ('PRODUCTION_COORDINATOR', 'production-pricing-routes:UPDATE'),
           ('ACCOUNTANT', 'production-pricing-routes:VIEW_PAGE'),
           ('ACCOUNTANT', 'production-pricing-routes:READ'),
           ('SYSTEM_ADMIN', 'production-pricing-routes:VIEW_PAGE'),
           ('SYSTEM_ADMIN', 'production-pricing-routes:READ'),
           ('SYSTEM_ADMIN', 'production-pricing-routes:UPDATE')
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
