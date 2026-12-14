-- =============================================================================
-- P9 (kltn-docs 17 §5.1, GT-9, GT-34): a failed delivery is no order status any more. A shipment that fails - recorded
-- by its driver, on their behalf, or by a correction - leaves the order where its shipments put it: SHIPPED, or
-- PARTIALLY_FULFILLED if it was; the failure case alone holds later batches back (BR-42, P7c). A correction that makes a
-- DELIVERED order no longer delivered in full takes it back to SHIPPED; a termination when nothing was delivered makes
-- it RETURNED (D58 point D). DELIVERY_FAILED stays in ck_order_status and the status history for the rows written
-- before. Module: ordering. The application states the same in OrderStatus.canTransitionTo and Order.shipmentsStatus.
--
--   1. No edge into DELIVERY_FAILED (from SHIPPED, PARTIALLY_FULFILLED, DELIVERED, RETURN_REQUESTED, RETURNED); its
--      edges out stay. In their place: SHIPPED -> RETURNED (a termination when nothing was delivered, or a shipment the
--      carrier brought back or lost with nothing delivered - before, the order passed DELIVERY_FAILED on the way), and
--      RETURN_REQUESTED / RETURNED -> SHIPPED (a claim that ends without money on an order one of whose deliveries was
--      corrected to a failure meanwhile, WF-05 BE-46 - before, -> DELIVERY_FAILED).
--   2. Every order still DELIVERY_FAILED moves to where its shipments put it now, as V20270401001100 let go of the old
--      holds: PARTIALLY_FULFILLED when it owes units no shipment holds (the rule of check_order_closed_without_refund),
--      SHIPPED otherwise - an order with every unit in a shipment and a failure still to be decided, or one handed over
--      whole before shipments were recorded on it. Its failure reason is cleared (ck_order_delivery_failure), a status
--      history row says why. No event is published: the order's next change of its shipments is looked at as usual.
-- Idempotent: run again, it finds no order DELIVERY_FAILED and no edge to delete. A MigrationUpgradeTest pins it
-- (NoOrderDeliveryFailedMigrationUpgradeTest); tools/db/qa/99_no_order_delivery_failed.sql checks the result.
-- =============================================================================

-- 1. ------------------------------------------------------------------------------------------------------------------
DELETE FROM ordering.order_status_transition WHERE to_status = 'DELIVERY_FAILED';

INSERT INTO ordering.order_status_transition (from_status, to_status)
VALUES ('SHIPPED', 'RETURNED'), ('RETURN_REQUESTED', 'SHIPPED'), ('RETURNED', 'SHIPPED')
ON CONFLICT DO NOTHING;

-- 2. ------------------------------------------------------------------------------------------------------------------
CREATE TEMP TABLE p9_moved ON COMMIT DROP AS
SELECT o.id,
       CASE WHEN (SELECT COALESCE(SUM(l.quantity - l.cancelled_quantity), 0) FROM ordering.order_line l
                   WHERE l.order_id = o.id)
                 > (SELECT COALESCE(SUM(sl.quantity), 0) FROM ordering.order_shipment_line sl
                      JOIN ordering.order_shipment s ON s.id = sl.shipment_id
                     WHERE s.order_id = o.id AND s.units_closed_at IS NULL)
                 AND EXISTS (SELECT 1 FROM ordering.order_shipment s WHERE s.order_id = o.id)
            THEN 'PARTIALLY_FULFILLED' ELSE 'SHIPPED' END AS moved_to,
       o.delivery_failure_reason AS failure_reason
  FROM ordering.customer_order o
 WHERE o.status = 'DELIVERY_FAILED';

UPDATE ordering.customer_order o
   SET status = m.moved_to, delivery_failure_reason = NULL, last_modified_at = NOW()
  FROM p9_moved m
 WHERE o.id = m.id;

INSERT INTO ordering.order_status_history (id, order_id, from_status, to_status, reason, actor_id, occurred_at,
                                           created_at)
SELECT gen_random_uuid(), m.id, 'DELIVERY_FAILED', m.moved_to,
       'DELIVERY_FAILED_RETIRED: a failed delivery is no order status (GT-34, V20270402001000)'
       || COALESCE('; failure ' || m.failure_reason, ''), NULL, NOW(), NOW()
  FROM p9_moved m;
