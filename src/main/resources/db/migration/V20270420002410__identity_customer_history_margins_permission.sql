-- =============================================================================
-- A customer's sales history gets permissions of its own (review SOAT-LUONG-A, A1; owner decision 16/12/2026).
--
-- GET /orders/customer-history/{customerId}/margins shows each sale's unit price, the cost at the time and the margin
-- on the price. It was gated on sales-cost-sheets:READ, which V20270420000400 grants the Production Coordinator so
-- that the coordinator can read unit costs; a cost is not a deal's margin. The short card was gated on
-- sales-quotes:READ, which the Accountant does not hold and the customer does. The owner's table (LUONG-NGHIEP-VU §6,
-- row "Lịch sử khách") as decided on 16/12/2026:
--
--   sales-customer-history          READ  Sales Staff (the customers they act for, checked by the service),
--                                         Sales Manager, Accountant, System Admin
--   sales-customer-history-margins  READ  Sales Manager, Accountant, System Admin (they read every customer)
--
-- The Production Coordinator and the customer hold neither. Every role that gained a grant advances app_role.version
-- in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-customer-history:READ', 'sales-customer-history', 'READ',
        'Read a customer''s sales history: orders, revenue, overdue money, failed deliveries, returns, last prices',
        0, NOW(), 'flyway'),
       (gen_random_uuid(), 'sales-customer-history-margins:READ', 'sales-customer-history-margins', 'READ',
        'Read a customer''s latest sales of each SKU with the cost at the time and the margin on the price',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('SALES_STAFF', 'sales-customer-history:READ'),
           ('SALES_MANAGER', 'sales-customer-history:READ'),
           ('ACCOUNTANT', 'sales-customer-history:READ'),
           ('SYSTEM_ADMIN', 'sales-customer-history:READ'),
           ('SALES_MANAGER', 'sales-customer-history-margins:READ'),
           ('ACCOUNTANT', 'sales-customer-history-margins:READ'),
           ('SYSTEM_ADMIN', 'sales-customer-history-margins:READ')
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
