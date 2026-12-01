-- =============================================================================
-- Warehouse Staff read the production orders coming to their warehouses (owner, 2026-12-01).
--
-- Staff receive goods (kltn-docs 03 §4.1) and have held procurement-goods-receipts:CREATE/UPDATE since the baseline,
-- but a receipt names a production order (POST /api/v1/goods-receipts) and its lines name the production order's lines
-- (PUT /{id}/lines): without production-orders:READ they could not list or open the order they were to receive, so the
-- receiving screen had nothing to choose from.
--
-- Granted: production-orders:READ only. The role's scope is WAREHOUSE, and every production-order read filters by the
-- caller's assigned warehouses (ProductionOrderService.visible, ProductionOrderQueriesAdapter), so staff see only the
-- orders received at their own warehouses - as the Warehouse Manager does. Not granted: production-dispatch:READ (the
-- slip, the dispatch log and the producer stay with those V20270130000100 gave them), nor CREATE/UPDATE.
--
-- The role that gained a grant advances app_role.version in the same transaction (ADR-0008, CLAUDE.md §5).
-- =============================================================================

WITH granted AS (
    INSERT INTO identity.role_permission (id, role_id, permission_id, version, created_at, created_by)
    SELECT gen_random_uuid(), role.id, permission.id, 0, NOW(), 'flyway'
      FROM identity.app_role role
     CROSS JOIN identity.permission permission
     WHERE role.code = 'WAREHOUSE_STAFF'
       AND permission.code = 'production-orders:READ'
    ON CONFLICT (role_id, permission_id) DO NOTHING
    RETURNING role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM granted);
