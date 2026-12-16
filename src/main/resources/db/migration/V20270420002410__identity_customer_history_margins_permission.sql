-- =============================================================================
-- The margins card of a customer's sales history gets a permission of its own (review SOAT-LUONG-A, A1).
--
-- GET /orders/customer-history/{customerId}/margins shows each sale's unit price, the cost at the time and the margin
-- on the price. It was gated on sales-cost-sheets:READ, which V20270420000400 grants the Production Coordinator and
-- the Accountant so that they can read unit costs; a cost is not a deal's margin. The owner's table (LUONG-NGHIEP-VU
-- §6, row "Lịch sử khách") gives the full card to the Sales Manager, the short card to Sales, and nothing to the
-- Accountant or the coordinator.
--
--   sales-customer-history-margins  READ  Sales Manager, System Admin
--
-- The short card stays on sales-quotes:READ (Sales Staff for their own customers, the Sales Manager, the admin; the
-- customer is refused by the service). Neither the Accountant nor the coordinator holds sales-quotes:READ. Every role
-- that gained a grant advances app_role.version in the same statement (ADR-0008).
-- =============================================================================

INSERT INTO identity.permission (id, code, resource, action, description, version, created_at, created_by)
VALUES (gen_random_uuid(), 'sales-customer-history-margins:READ', 'sales-customer-history-margins', 'READ',
        'Read a customer''s latest sales of each SKU with the cost at the time and the margin on the price',
        0, NOW(), 'flyway')
ON CONFLICT (code) DO NOTHING;

WITH grantee (role_code, permission_code) AS (
    VALUES ('SALES_MANAGER', 'sales-customer-history-margins:READ'),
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
