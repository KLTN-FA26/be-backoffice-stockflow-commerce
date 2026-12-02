-- LC-HUY / LC-SAUXEP (owner decisions, 2026-12-02): an order is cancelled, and its delivery address changes, until the
-- first carton of the order is scanned onto a truck - even once it is packed and its cartons are labelled. From then on
-- neither (409 ORDER_ALREADY_LOADING). The fact is the order's own, written by the loading scan under the order's lock.
--
-- 1. The column, and its backfill: an order with a carton on a truck (active scan, or one scanned off - the lock is sticky
--    like the application's) is locked from its first scan.
-- 2. PACKED -> CANCELLED: a packed order not loaded yet is cancelled; its cartons go back to the shelf through the
--    put-back queue and its shipment leaves any plan (fulfillment's cancellation listener, already there).

ALTER TABLE ordering.customer_order ADD COLUMN loading_started_at timestamptz;

COMMENT ON COLUMN ordering.customer_order.loading_started_at IS
    'LC-HUY / LC-SAUXEP: when the first carton of the order was scanned onto a truck; from then it is not cancelled and its delivery address does not change';

UPDATE ordering.customer_order o
   SET loading_started_at = first_scan.at
  FROM (SELECT s.order_id, min(l.loaded_at) AS at
          FROM fulfillment.dispatch_load_package l
          JOIN fulfillment.shipment s ON s.id = l.shipment_id
         GROUP BY s.order_id) first_scan
 WHERE first_scan.order_id = o.id
   AND o.loading_started_at IS NULL;

-- An order past loading with no scan on record (handed over whole, before loads recorded scans): locked as well.
UPDATE ordering.customer_order
   SET loading_started_at = COALESCE(goods_left_at, shipped_at, placed_at)
 WHERE loading_started_at IS NULL
   AND (goods_left_at IS NOT NULL OR shipped_at IS NOT NULL
        OR status IN ('PARTIALLY_FULFILLED', 'SHIPPED', 'DELIVERY_FAILED', 'DELIVERED', 'RETURN_REQUESTED', 'RETURNED',
                      'REFUNDED', 'PARTIALLY_REFUNDED', 'COMPLETED', 'CLOSED'));

INSERT INTO ordering.order_status_transition (from_status, to_status)
VALUES ('PACKED', 'CANCELLED')
ON CONFLICT DO NOTHING;
