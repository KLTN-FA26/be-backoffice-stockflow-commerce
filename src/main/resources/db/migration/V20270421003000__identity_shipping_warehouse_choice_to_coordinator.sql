-- =============================================================================
-- The shipping warehouse is chosen by hand by the Production Coordinator, no longer by Sales (quote rework 2026-12-18;
-- THIET-KE-BE §2 L3, HOP-DONG-API §8.2, owner decision QUYET-DINH step 7: "Sale không còn liên quan tới kho").
--
--   sales-order-shipping-warehouses:UPDATE   revoked from SALES_STAFF and SALES_MANAGER, granted to
--                                            PRODUCTION_COORDINATOR; SYSTEM_ADMIN keeps it. READ unchanged.
--
-- An order drawn from a pricing request ships from its route's warehouse, chosen by the system when it is confirmed;
-- the manual choice (PUT /orders/{id}/shipping-warehouse) is left for the orders without a pricing request (fixtures,
-- seeded history) and refuses the others (ORDER_SHIPPING_WAREHOUSE_FROM_ROUTE). Every role whose grants changed
-- advances app_role.version in this file (ADR-0008), so holders do not keep the old grant from the cache.
-- =============================================================================

WITH revoked AS (
    DELETE FROM identity.role_permission rp
     USING identity.app_role r, identity.permission p
     WHERE rp.role_id = r.id AND rp.permission_id = p.id
       AND p.code = 'sales-order-shipping-warehouses:UPDATE'
       AND r.code IN ('SALES_STAFF', 'SALES_MANAGER')
    RETURNING rp.role_id
),
granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), r.id, p.id, 0, NOW(), 'flyway'
      FROM identity.app_role r
      JOIN identity.permission p ON p.code = 'sales-order-shipping-warehouses:UPDATE'
     WHERE r.code = 'PRODUCTION_COORDINATOR'
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT role_id FROM revoked UNION SELECT role_id FROM granted);

UPDATE identity.permission
   SET description = 'Choose by hand the warehouse an order without a pricing request ships from (Production Coordinator)',
       last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE code = 'sales-order-shipping-warehouses:UPDATE';
