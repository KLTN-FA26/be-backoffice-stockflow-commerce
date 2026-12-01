-- =============================================================================
-- The Production Coordinator no longer reads the sales contract (kltn-docs 00 §2.1).
--
-- V20261108002700 (4A-2) granted PRODUCTION_COORDINATOR sales-contracts:READ so that it could see what a contract
-- schedules when it draws production orders up. Nothing it does needs that grant now:
--   - the production order services read the live contract themselves (SalesContractRepository.findLiveByOrderId:
--     batches, need dates, free sample rounds), with no permission check;
--   - the schedule has its own code, sales-order-delivery-batches:READ (V20261124000650), which the coordinator holds.
-- What the grant still opened was the contract itself: the contract list, its prices, payment plan, revisions, PDFs,
-- the signed file and the liquidation paper. 00 §2.1 gives the coordinator none of that ("không chat với khách"; only
-- the Accountant is named as reading contracts besides Sales), so it is revoked.
--
-- Kept: sales-order-shipping-warehouses:READ - the order's stock coverage per delivery batch, which is what a
-- production order is drawn up for (17 §4.3); and sales-orders:READ.
--
-- The role that lost a grant advances app_role.version in the same transaction (ADR-0008).
-- =============================================================================
WITH revoked AS (
    DELETE FROM identity.role_permission rp
     USING identity.app_role r, identity.permission p
     WHERE rp.role_id = r.id
       AND rp.permission_id = p.id
       AND r.code = 'PRODUCTION_COORDINATOR'
       AND p.code = 'sales-contracts:READ'
    RETURNING rp.role_id
)
UPDATE identity.app_role
   SET version = version + 1, last_modified_at = NOW(), last_modified_by = 'flyway'
 WHERE id IN (SELECT DISTINCT role_id FROM revoked);
