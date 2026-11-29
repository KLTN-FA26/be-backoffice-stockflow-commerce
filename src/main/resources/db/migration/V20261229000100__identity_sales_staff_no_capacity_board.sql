-- =============================================================================
-- Sales Staff no longer read the warehouse capacity board (kltn-docs 06 §2, §4.6 step 5; 17 §4.2 step 2, BR-25;
-- decided again 2026-11-29).
--
-- V20261125000100 granted warehouse-capacity:VIEW_PAGE and :READ to SALES_STAFF so Sales could weigh each warehouse's
-- room when choosing the shipping warehouse. The owner decided that Sales see no m³: the choosing dialog only warns
-- "the warehouse may lack room - ask the Production Coordinator first" (ShippingWarehouseController.OptionsResponse,
-- under sales-order-shipping-warehouses:READ, which Sales keep). The board stays with the warehouse manager, the
-- Production Coordinator and the Sales Manager.
--
-- The role that lost a grant advances app_role.version in the same transaction (ADR-0008, CLAUDE.md §5), so no holder
-- keeps a cached matrix with it.
-- =============================================================================

WITH revoked AS (
    DELETE FROM identity.role_permission rp
     USING identity.app_role role, identity.permission permission
     WHERE rp.role_id = role.id
       AND rp.permission_id = permission.id
       AND role.code = 'SALES_STAFF'
       AND permission.code IN ('warehouse-capacity:VIEW_PAGE', 'warehouse-capacity:READ')
    RETURNING rp.role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM revoked);
