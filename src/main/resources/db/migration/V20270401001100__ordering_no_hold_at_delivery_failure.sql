-- =============================================================================
-- P7c (owner decision 12/12/2026; kltn-docs 17 BR-42, GT-9): a failed delivery does not put the order ON_HOLD any more -
-- the failure case alone holds the order's later batches back (OrderReleaseService.caseAwaitsSales). The application
-- raises no DELIVERY_FAILED hold (Order.holdForFailedDelivery, awaitDecisionOnReturn, holdAgainForDecision) and lets go
-- of one it still reads (Order.deliveryFailureHoldUndone). This migration lets go of the ones written before, once:
--
--   1. every order ON_HOLD for DELIVERY_FAILED goes back to the status it was held from (PARTIALLY_FULFILLED, as the
--      hold always recorded it), its hold fields cleared, a status history row saying why; its open DELIVERY_FAILED
--      order_hold rows resolved with the same note;
--   2. a hold of another reason the failure suspended (raised by hand, still open) holds the order again - the newest
--      one, as OrderServiceImpl.restoreSuspended does: ON_HOLD for that reason, from the same status.
-- Idempotent: an order no longer held for DELIVERY_FAILED is not touched. A MigrationUpgradeTest pins it
-- (NoHoldAtDeliveryFailureMigrationUpgradeTest).
-- =============================================================================

CREATE TEMP TABLE p7c_lifted ON COMMIT DROP AS
SELECT o.id, o.status_before_hold AS back_to
  FROM ordering.customer_order o
 WHERE o.status = 'ON_HOLD' AND o.hold_reason = 'DELIVERY_FAILED';

UPDATE ordering.customer_order o
   SET status = l.back_to, hold_reason = NULL, status_before_hold = NULL, hold_note = NULL,
       last_modified_at = NOW()
  FROM p7c_lifted l
 WHERE o.id = l.id;

INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                           created_at)
SELECT gen_random_uuid(), l.id, 'ON_HOLD', l.back_to, 'HOLD_RESOLVED_DELIVERY_FAILED: no hold at a failed delivery '
       || '(BR-42, V20270401001100)', NULL, NOW(), NOW()
  FROM p7c_lifted l;

-- Resolved in the name of whoever raised it, else of whoever put the order on hold (ck_order_hold_resolution wants a
-- resolver); a row with neither - raised by the system - is set aside (suspended) instead: it holds nothing.
UPDATE ordering.order_hold h
   SET resolved_at = NOW(), resolution_note = 'No hold at a failed delivery (BR-42); its case holds later batches back',
       resolved_by = coalesce(h.raised_by, (SELECT sh.actor_id FROM ordering.order_status_history sh
                                             WHERE sh.order_id = h.order_id AND sh.to_status = 'ON_HOLD'
                                               AND sh.actor_id IS NOT NULL
                                             ORDER BY sh.occurred_at DESC LIMIT 1))
 WHERE h.reason = 'DELIVERY_FAILED' AND h.resolved_at IS NULL
   AND h.order_id IN (SELECT id FROM p7c_lifted)
   AND coalesce(h.raised_by, (SELECT sh.actor_id FROM ordering.order_status_history sh
                               WHERE sh.order_id = h.order_id AND sh.to_status = 'ON_HOLD'
                                 AND sh.actor_id IS NOT NULL LIMIT 1)) IS NOT NULL;
UPDATE ordering.order_hold h
   SET suspended_at = coalesce(h.suspended_at, NOW())
 WHERE h.reason = 'DELIVERY_FAILED' AND h.resolved_at IS NULL
   AND h.order_id IN (SELECT id FROM p7c_lifted);

-- 2. The newest suspended hold raised by hand holds the order again.
CREATE TEMP TABLE p7c_restored ON COMMIT DROP AS
SELECT DISTINCT ON (h.order_id) h.id AS hold_id, h.order_id, h.reason, h.note, l.back_to
  FROM ordering.order_hold h
  JOIN p7c_lifted l ON l.id = h.order_id
 WHERE h.resolved_at IS NULL AND h.suspended_at IS NOT NULL
   AND h.reason IN ('PAYMENT', 'ADDRESS', 'INVENTORY', 'CUSTOMER', 'FRAUD', 'OTHER')
 ORDER BY h.order_id, h.raised_at DESC;

UPDATE ordering.order_hold h SET suspended_at = NULL
  FROM p7c_restored r WHERE h.id = r.hold_id;

UPDATE ordering.customer_order o
   SET status = 'ON_HOLD', hold_reason = r.reason, status_before_hold = r.back_to,
       hold_note = coalesce(r.note, 'Suspended while a failed delivery was decided'), last_modified_at = NOW()
  FROM p7c_restored r
 WHERE o.id = r.order_id;

INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                           created_at)
SELECT gen_random_uuid(), r.order_id, r.back_to, 'ON_HOLD', 'HOLD_RESTORED_' || r.reason || ' (V20270401001100)', NULL,
       NOW(), NOW()
  FROM p7c_restored r;
